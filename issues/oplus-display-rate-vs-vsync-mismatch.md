# OnePlus Pad 2: reported 120 Hz, actual vsync ~50 Hz

On OnePlus Pad 2 (OPD2413, Android 16 / OxygenOS 16, Adreno 830)
`query-state` reports `output_refresh_mhz=120000`, but the compositor's
`AChoreographer` ticks and `vsync_period_ns` show ~19.97 ms (~50 Hz).
X11 and Vulkan clients are paced at ~50 fps:

- `libhybris::test_vkcube_renders_via_ahb` renders continuously (it no
  longer crashes) but fails its ">=95% of output_refresh_mhz" assertion:
  150 frames in 2.996 s of vsync time = 50.1 fps.
- `es2gears_x11` reports ~50 fps; `WAYLAND_DEBUG=client` shows a 20 ms
  frame-callback / commit cadence.

`output_refresh_mhz` comes from `CompositorActivity`'s
`Display.getRefreshRate()` (persisted in `Settings.outputRefreshMhz`).
The app therefore believes the display runs at 120 Hz while the
per-app vsync is 50 Hz. ColorOS appears to apply a frame-rate policy
that `Display.getRefreshRate()` does not reflect — or the compositor
Activity is not the foreground app under the broker test harness, so
Android throttles its Choreographer.

Not a crash and not a correctness bug. The compositor's frame clock
already measures the true period (`vsync_period_ns`). Options:

- derive `output_refresh_mhz` (and `wl_output.mode`) from the measured
  vsync period once a few ticks have landed, keeping the Activity value
  as the provisional startup mode;
- or expose both and relax `assert_client_at_refresh_rate` to the
  measured period.

Check while the compositor Activity is actually focused, in one
session: `Display.getRefreshRate()`, `Display.getMode().getRefreshRate()`,
`Surface.setFrameRate`, and `AChoreographer` deltas.
