package me.phie.tawc.dev

import me.phie.tawc.AppPaths
import me.phie.tawc.Settings
import me.phie.tawc.audio.AudioBridge
import me.phie.tawc.audio.FifoEndpoint
import me.phie.tawc.audio.GuestAudio
import me.phie.tawc.install.Installation

/**
 * Debug-only audio surfaces (notes/audio.md, notes/exec-broker.md).
 *
 * | Action | Args | Effect |
 * |--------|------|--------|
 * | `audio-start` | `id` | Start the distro's PulseAudio stack and wait for it |
 * | `audio-stop` | `id` | Stop the daemon, reader, and endpoint |
 * | `audio-status` | optional `id` | Print one `key=value` line per distro |
 * | `audio-set-enabled` | `enabled` | Toggle [Settings.audioOutput], stopping when off |
 * | `audio-bridge-start` | `id` | Create the FIFO + Android reader only (no daemon) |
 * | `audio-bridge-stop` | `id` | Stop the reader and remove the FIFO |
 */
internal object AudioActions {
    fun registerAll() {
        ActionRegistry.register("audio-start", StartAction)
        ActionRegistry.register("audio-stop", StopAction)
        ActionRegistry.register("audio-status", StatusAction)
        ActionRegistry.register("audio-set-enabled", SetEnabledAction)
        ActionRegistry.register("audio-bridge-start", BridgeStartAction)
        ActionRegistry.register("audio-bridge-stop", BridgeStopAction)
        ActionRegistry.register("guest-run", GuestRunAction)
    }

    private fun idArg(args: Map<String, String>, ctx: ActionContext, action: String): String? {
        val id = args["id"]
        if (id == null || !Installation.isValidId(id)) {
            ctx.err("$action: --arg id=<installId> required")
            return null
        }
        return id
    }

    private object StartAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val id = idArg(args, ctx, "audio-start") ?: return 2
            if (!Settings.audioOutput) {
                ctx.out("audio=none reason=disabled")
                return 1
            }
            ctx.out(
                GuestAudio.startNow(
                    ctx.appContext,
                    id,
                    withBridge = args["bridge"] != "false",
                    scriptOverride = args["cmd"],
                ),
            )
            return 0
        }
    }

    private object StopAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val id = idArg(args, ctx, "audio-stop") ?: return 2
            GuestAudio.stop(id)
            ctx.out("audio=stopped id=$id")
            return 0
        }
    }

    private object StatusAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val id = args["id"]
            if (id != null && !Installation.isValidId(id)) {
                ctx.err("audio-status: invalid id '$id'")
                return 2
            }
            ctx.out(GuestAudio.status(id))
            return 0
        }
    }

    private object SetEnabledAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val enabled = when (args["enabled"]) {
                "true" -> true
                "false" -> false
                else -> {
                    ctx.err("audio-set-enabled: --arg enabled=true|false required")
                    return 2
                }
            }
            Settings.audioOutput = enabled
            if (!enabled) GuestAudio.stopAll()
            ctx.out("audio.enabled=$enabled")
            return 0
        }
    }

    private object BridgeStartAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val id = idArg(args, ctx, "audio-bridge-start") ?: return 2
            val fifo = GuestAudio.endpoint(id)
                ?: AppPaths.from(ctx.appContext).audioOut(id)
            // Never unlink an existing endpoint: the guest daemon has
            // it open, and a new inode would leave the reader polling a
            // FIFO nobody writes to.
            FifoEndpoint.ensure(fifo)
            AudioBridge.add(ctx.appContext, id, fifo)
            ctx.out(AudioBridge.snapshot(id).firstOrNull() ?: "id=$id state=starting")
            return 0
        }
    }

    private object GuestRunAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val id = idArg(args, ctx, "guest-run") ?: return 2
            val cmd = args["cmd"] ?: run {
                ctx.err("guest-run: --arg cmd=<command> required")
                return 2
            }
            val app = ctx.appContext.applicationContext
            val store = me.phie.tawc.install.InstallationStore(app)
            val inst = store.load(id) ?: run {
                ctx.err("guest-run: no such install '$id'")
                return 2
            }
            val method = me.phie.tawc.install.InstallationMethod.forKey(app, inst.method)
                ?: run {
                    ctx.err("guest-run: method '${inst.method}' is disabled")
                    return 2
                }
            me.phie.tawc.install.UserRootfsSession.startInside(
                app,
                method,
                store.rootfsDir(id).absolutePath,
                cmd,
                label = "guest-run $id",
            )
            ctx.out("guest-run started id=$id")
            return 0
        }
    }

    private object BridgeStopAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val id = idArg(args, ctx, "audio-bridge-stop") ?: return 2
            AudioBridge.remove(id)
            FifoEndpoint.delete(AppPaths.from(ctx.appContext).audioOut(id))
            ctx.out("id=$id state=stopped")
            return 0
        }
    }
}