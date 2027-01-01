// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Verifies two-way volume step quantization prevents 15-step Android vs 16-step iOS echo loops. */
public final class VolumeSyncTest {
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError("FAIL: " + label);
        System.out.println("ok: " + label);
    }

    public static void main(String[] args) {
        // Reproduces the 15-step Android vs 16-step iOS midpoint bug:
        // iOS sends 8/16 = 0.5f, Android rounds to step 8/15 = 0.53333336f.
        // Without recording the quantized level, |8/15f - 0.5f| = 0.03333336f > 0.5f/15f,
        // causing volumePoll to echo the volume back to iOS and repeatedly blink the HUD.
        int max15 = 15;
        float iosHalf = 8f / 16f;
        int step = VolumeSync.toStep(iosHalf, max15);
        check(step == 8, "0.5f rounds to Android step 8 of 15");
        float applied = VolumeSync.quantize(iosHalf, max15);
        float polled = step / (float) max15;
        check(!VolumeSync.hasChanged(polled, applied, max15),
                "polled Android step does not echo back after guest 0.5f");

        // Every iOS 16-step level across common Android maxVolume scales must settle without echo.
        int[] scales = {15, 25, 30, 150};
        for (int max : scales) {
            for (int iosStep = 0; iosStep <= 16; iosStep++) {
                float guest = iosStep / 16f;
                int androidStep = VolumeSync.toStep(guest, max);
                float sent = VolumeSync.quantize(guest, max);
                float readBack = androidStep / (float) max;
                if (VolumeSync.hasChanged(readBack, sent, max)) {
                    throw new AssertionError("FAIL: echo on max=" + max + " iosStep=" + iosStep);
                }
            }
        }
        System.out.println("ok: all 17 iOS steps settle across Android scales 15/25/30/150");

        // Real single-step changes on Android must still be detected and forwarded to iOS.
        for (int max : scales) {
            for (int s = 0; s < max; s++) {
                float cur = s / (float) max;
                float next = (s + 1) / (float) max;
                if (!VolumeSync.hasChanged(next, cur, max)) {
                    throw new AssertionError("FAIL: missed +1 step at max=" + max + " s=" + s);
                }
                if (!VolumeSync.hasChanged(cur, next, max)) {
                    throw new AssertionError("FAIL: missed -1 step at max=" + max + " s=" + s);
                }
            }
        }
        System.out.println("ok: all real +/-1 Android step changes are detected");

        // Initial unset sentVolume (-1) always reports changed, and out-of-range inputs clamp.
        check(VolumeSync.hasChanged(0f, -1f, max15), "unset sentVolume triggers initial sync");
        check(VolumeSync.toStep(-0.5f, max15) == 0, "negative volume clamps to 0");
        check(VolumeSync.toStep(1.5f, max15) == max15, "volume > 1 clamps to maxVolume");

        // Host-only Android Bluetooth headsets on API 36 (unsupported) and on API 37 before
        // any macOS guest pairing/session must NOT pin iDroid Speakers or disable volume sync.
        VolumeSync.MacSpeakerSync macSync = new VolumeSync.MacSpeakerSync();
        check(!macSync.isolated(), "macOS speaker starts unisolated");
        check(!macSync.updateRoutes(false, false, true) && !macSync.isolated(),
                "API 36 host-only A2DP headset keeps normal Android routing");
        check(!macSync.updateRoutes(true, false, true) && !macSync.isolated(),
                "API 37 host-only A2DP headset before guest pairing keeps normal routing");

        // Once a supported macOS Bluetooth audio session activates, isolation latches.
        check(!macSync.updateRoutes(true, true, true) && macSync.isolated(),
                "active guest ACL + host A2DP isolates macOS speaker");
        // Manual macOS Disconnect drops guest ACL while Android keeps physical A2DP:
        // macOS iDroid Speakers must remain pinned and decoupled (no return to speaker sync).
        check(!macSync.updateRoutes(true, false, true) && macSync.isolated(),
                "manual macOS Disconnect with physical A2DP still connected keeps speaker isolated");
        // Once Android's physical A2DP disconnects too, isolation ends cleanly.
        check(macSync.updateRoutes(true, false, false) && !macSync.isolated(),
                "physical A2DP disconnect ends isolation and returns to speaker sync");
        // A later host-only headset (never paired to macOS) must again remain unisolated.
        check(!macSync.updateRoutes(true, false, true) && !macSync.isolated(),
                "subsequent host-only headset after physical disconnect stays unisolated");
        check(!macSync.updateRoutes(true, false, false) && !macSync.isolated(),
                "clearing subsequent host-only headset does not emit spurious return");

        // Activity recreation while a guest-only manual Disconnect is latched on physical A2DP
        // preserves isolation until physical A2DP disconnects.
        VolumeSync.MacSpeakerSync recreatedSync = new VolumeSync.MacSpeakerSync();
        check(!recreatedSync.updateRoutes(true, false, true, true) && recreatedSync.isolated(),
                "latched manual Disconnect restores speaker isolation across recreation");
        check(recreatedSync.updateRoutes(true, false, false, false) && !recreatedSync.isolated(),
                "physical A2DP disconnect clears restored isolation");

        // Reverse teardown order (physical A2DP removed just before guest ACL stops).
        check(!macSync.updateRoutes(true, true, true) && macSync.isolated(),
                "re-entering isolation on reconnect");
        check(!macSync.updateRoutes(true, true, false) && macSync.isolated(),
                "guest ACL still active keeps isolation until BluetoothOutput finishes stopping");
        check(macSync.updateRoutes(true, false, false) && !macSync.isolated(),
                "final guest ACL stop completes return to speaker sync");

        // Immediate mute / manual volume adjustment right after route switch must never be swallowed.
        long t0 = 10_000L;
        macSync.onSeededAfterTransition(0.75f, 0.50f, max15, t0);
        check(!macSync.consumeStaleEcho(0f, max15, t0 + 50L),
                "immediate mute right after route transition is preserved");
        // Once a real user adjustment arrives, the stale expectation is cleared even if
        // the user later raises volume back to 0.75f within the window.
        check(!macSync.consumeStaleEcho(0.75f, max15, t0 + 100L),
                "later intentional adjustment to prior level is preserved");

        // A single in-flight echo of the exact pre-transition speaker level is dropped once.
        macSync.onSeededAfterTransition(0.75f, 0.50f, max15, t0);
        check(macSync.consumeStaleEcho(0.75f, max15, t0 + 50L),
                "single in-flight pre-transition echo within window is suppressed");
        check(!macSync.consumeStaleEcho(0.75f, max15, t0 + 100L),
                "second update at same level is treated as intentional user change");

        // When no echo arrives (guest applies host seed without echoing back), the stale
        // expectation expires promptly so later selecting the prior level (including 0) applies.
        macSync.onSeededAfterTransition(0f, 0.50f, max15, t0);
        check(!macSync.consumeStaleEcho(0f, max15, t0 + VolumeSync.MacSpeakerSync.STALE_ECHO_WINDOW_MS),
                "selecting prior mute (0) after window expires with no echo is preserved");
        macSync.onSeededAfterTransition(0.75f, 0.50f, max15, t0);
        check(!macSync.consumeStaleEcho(0.75f, max15, t0 + VolumeSync.MacSpeakerSync.STALE_ECHO_WINDOW_MS + 100L),
                "selecting prior non-zero level after window expires with no echo is preserved");
        System.out.println("VolumeSyncTest passed");
    }
}
