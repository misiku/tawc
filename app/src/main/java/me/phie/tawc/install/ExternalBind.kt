package me.phie.tawc.install

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * One user-configured bind of a host directory into a rootfs, persisted
 * in [Installation.externalBinds]. The canonical use is exposing shared
 * storage (`/storage/emulated/0`) inside the rootfs so files survive
 * uninstall and are visible to other Android apps — see
 * notes/external-binds.md.
 *
 * Consumed by every install method: tawcroot and proot emit `-b`
 * rewrites, chroot real bind mounts ([ChrootMounter]). [forSpawn] is
 * the shared metadata load + fail-closed validation every spawn
 * surface calls.
 */
data class ExternalBind(
    /** Absolute host directory, e.g. `/storage/emulated/0`. Picked by
     * the user (or a common-dir suggestion); never auto-created. */
    val hostPath: String,
    /** Absolute in-rootfs path the host dir appears at. Pre-created
     * before each spawn. */
    val guestPath: String,
    /** Guest writes/deletes into the bind fail with `EROFS` when true
     * (tawcroot `-b src:dst:ro`, notes/tawcroot/path-translation.md
     * §"Read-only binds"). Default false keeps legacy records and the
     * canonical save-into-shared-storage use writable. The `:ro`
     * suffix is appended only at argv-emit time in
     * [TawcrootMethod.bindSpecs] — never stored in the paths, whose
     * `:` rejection in [validationError] is load-bearing. */
    val readOnly: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        // "kind" reserves room for non-path bind sources later;
        // fromJsonArray skips kinds it doesn't know.
        put("kind", KIND_PATH)
        put("hostPath", hostPath)
        put("guestPath", guestPath)
        put("readOnly", readOnly)
    }

    /**
     * Structural validity check shared by every surface that accepts a
     * bind (manage-binds dialog, install service, spawn path). Returns
     * a human-readable problem or null when the shape is fine. Runtime
     * access checks (host dir exists, all-files access granted) are
     * separate — see [TawcrootMethod].
     *
     * The `:` rejection is load-bearing: binds travel to tawcroot as
     * `-b src:dst` argv entries, so a colon in either path would split
     * wrong.
     */
    fun validationError(): String? {
        for ((name, path) in listOf("host path" to hostPath, "guest path" to guestPath)) {
            if (!path.startsWith("/")) return "$name '$path' must be absolute"
            if (path.contains(":")) return "$name '$path' must not contain ':'"
            // `//` would make File(rootfs, path.removePrefix("/"))
            // treat the remainder as absolute for some components.
            if (path.contains("//")) return "$name '$path' must not contain '//'"
            if (path.any { it < ' ' }) return "$name must not contain control characters"
            if (path.splitToSequence('/').any { it == ".." }) {
                return "$name '$path' must not contain '..'"
            }
        }
        if (guestPath == "/") return "guest path must not be '/'"
        // A '.' component would mount/mkdir over an existing path
        // (e.g. guest "/." aliases the rootfs itself).
        if (guestPath.splitToSequence('/').any { it == "." }) {
            return "guest path '$guestPath' must not contain '.'"
        }
        return null
    }

    companion object {
        const val KIND_PATH = "path"

        /**
         * Per-install cap, enforced by every accepting surface.
         * tawcroot's bind table holds `TAWCROOT_MAX_BINDS` (32) entries
         * and the built-in system/share set uses up to 13; past the
         * table limit tawcroot exits before the fail-closed Kotlin
         * checks can produce a readable error, so cap well below it.
         * proot/chroot have no table limit, but share the same cap so
         * the UI and import path stay method-agnostic.
         */
        const val MAX_BINDS = 16

        /**
         * The install's external binds, validated for a spawn of
         * [rootfs]. Resolves the install id from the rootfs location
         * (`<distros>/<id>/rootfs`) so every spawn surface — broker
         * RUNINSIDE, RunCommandOp, the in-app terminal, install
         * pipeline steps — picks the binds up without threading
         * [Installation] through its call chains. A rootfs outside the
         * store (shouldn't happen in practice) gets an empty list.
         *
         * Fail closed (notes/external-binds.md): a structurally bad
         * bind, a missing host dir, or a revoked all-files grant
         * refuses the spawn with an actionable error instead of
         * silently launching without the bind.
         */
        internal fun forSpawn(store: InstallationStore, rootfs: String): List<ExternalBind> {
            val id = store.idForRootfs(rootfs) ?: return emptyList()
            val binds = store.load(id)?.externalBinds ?: emptyList()
            for (bind in binds) {
                spawnError(bind)?.let { throw IOException(it) }
            }
            return binds
        }

        /**
         * Pure-ish per-bind spawn check; the environment inputs are
         * injectable so unit tests don't need a device.
         */
        internal fun spawnError(
            bind: ExternalBind,
            grantRequired: Boolean = AllFilesAccess.requiresGrant(bind.hostPath),
            grantGranted: Boolean = AllFilesAccess.granted(),
            hostDirExists: Boolean = File(bind.hostPath).isDirectory,
        ): String? {
            bind.validationError()?.let {
                return "external bind ${bind.guestPath}: $it (edit it under Manage binds)"
            }
            // Grant check first: without it, even stat on shared
            // storage can fail and the missing-dir error would
            // misdiagnose a revoked grant as a deleted directory.
            if (grantRequired && !grantGranted) {
                return "external bind ${bind.guestPath}: ${bind.hostPath} needs all-files access; " +
                    "grant it in system settings (Manage binds > Grant access) or remove the bind"
            }
            if (!hostDirExists) {
                // requiresGrant only knows the canonical shared-storage
                // prefixes; aliases like /mnt/user/0 stat as missing
                // when the grant is absent, so hint at that here.
                val grantHint = if (!grantGranted) {
                    " (if this is shared storage, granting all-files access may be required)"
                } else ""
                return "external bind ${bind.guestPath}: host dir ${bind.hostPath} does not exist; " +
                    "create it or remove the bind under Manage binds$grantHint"
            }
            return null
        }

        fun toJsonArray(binds: List<ExternalBind>): JSONArray =
            JSONArray().apply { for (b in binds) put(b.toJson()) }

        /** Parse a persisted bind list. Entries with an unknown `kind`
         * are skipped (forward compat — ditto unknown keys, e.g. the
         * retired `label`); malformed entries throw. */
        fun fromJsonArray(arr: JSONArray): List<ExternalBind> = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("kind", KIND_PATH) != KIND_PATH) continue
                add(ExternalBind(
                    hostPath = o.getString("hostPath"),
                    guestPath = o.getString("guestPath"),
                    readOnly = o.optBoolean("readOnly", false),
                ))
            }
        }
    }
}
