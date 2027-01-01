// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Quantization helpers for two-way volume sync between iOS and Android's integer media steps. */
final class VolumeSync {
    private VolumeSync() { }

    /** Nearest Android stream step for a normalized 0..1 volume level. */
    static int toStep(float volume, int maxVolume) {
        if (maxVolume <= 0) return 0;
        int step = Math.round(volume * maxVolume);
        if (step < 0) return 0;
        if (step > maxVolume) return maxVolume;
        return step;
    }

    /** Normalized 0..1 level actually applied to Android after integer step quantization. */
    static float quantize(float volume, int maxVolume) {
        if (maxVolume <= 0) return volume;
        return toStep(volume, maxVolume) / (float) maxVolume;
    }

    /** Whether Android's current normalized level differs from the last sent level by a real step. */
    static boolean hasChanged(float current, float sent, int maxVolume) {
        if (sent < 0) return true;
        if (maxVolume <= 0) return current != sent;
        return Math.abs(current - sent) > 0.55f / maxVolume;
    }

    /**
     * Tracks macOS iDroid Speakers isolation across the guest Bluetooth ACL and Android's
     * physical A2DP route, plus a short-lived one-shot stale-echo filter when returning to
     * unpinned built-in speaker sync.
     */
    static final class MacSpeakerSync {
        /**
         * Bound on how long an already in-flight pre-transition guest volume packet may be
         * suppressed after reseeding macOS Speaker. Because guest/audio/idroid_audio.c
         * applies host seeds without reporting them back, any pending expectation must
         * expire promptly so a later intentional adjustment to the prior level (including
         * mute / 0) is never discarded.
         */
        static final long STALE_ECHO_WINDOW_MS = 500L;

        private boolean guestBtActive;
        private boolean hostA2dpActive;
        private boolean isolationLatched;
        private float expectedStaleLevel = -1f;
        private long staleExpiresAtMs;

        synchronized boolean isolated() {
            return guestBtActive || (isolationLatched && hostA2dpActive);
        }

        /**
         * Updates guest ACL and physical Android A2DP route states.
         * Speaker isolation activates only when a supported macOS Bluetooth audio session
         * is active (never for a host-only Android A2DP headset on API < 37 or before a
         * macOS guest session has started), stays latched across a guest-only disconnect
         * while Android's physical A2DP route remains connected, and clears on physical
         * disconnect. Returns true only when isolation transitions from true to false.
         */
        synchronized boolean updateRoutes(boolean supported, boolean guestBt, boolean hostA2dp) {
            return updateRoutes(supported, guestBt, hostA2dp, false);
        }

        synchronized boolean updateRoutes(boolean supported, boolean guestBt,
                                          boolean hostA2dp, boolean latchedDisconnect) {
            boolean wasIsolated = isolated();
            if (!supported) {
                guestBtActive = false;
                hostA2dpActive = false;
                isolationLatched = false;
            } else {
                guestBtActive = guestBt;
                hostA2dpActive = hostA2dp;
                if (!hostA2dp) {
                    isolationLatched = false;
                } else if (guestBt || latchedDisconnect) {
                    isolationLatched = true;
                }
            }
            boolean nowIsolated = isolated();
            if (nowIsolated) clearStaleExpectation();
            return wasIsolated && !nowIsolated;
        }

        /**
         * Records a single identifiable pre-transition speaker level that may still be in
         * flight when macOS Speaker is seeded with Android's live speaker volume, expiring
         * after {@link #STALE_ECHO_WINDOW_MS}. Any other level (including immediate mute or
         * user volume changes) is preserved immediately.
         */
        synchronized void onSeededAfterTransition(float priorGuestLevel, float seedLevel,
                                                  int maxVolume, long nowMs) {
            if (priorGuestLevel >= 0f && hasChanged(priorGuestLevel, seedLevel, maxVolume)) {
                expectedStaleLevel = priorGuestLevel;
                staleExpiresAtMs = nowMs + STALE_ECHO_WINDOW_MS;
            } else {
                clearStaleExpectation();
            }
        }

        synchronized void clearStaleExpectation() {
            expectedStaleLevel = -1f;
            staleExpiresAtMs = 0L;
        }

        /**
         * Consumes a single exact-match pre-transition stale echo within the transition
         * window. Once the window expires or any non-matching update arrives, the
         * expectation is cleared and false is returned so real user edits apply immediately.
         */
        synchronized boolean consumeStaleEcho(float guestLevel, int maxVolume, long nowMs) {
            if (expectedStaleLevel < 0f) return false;
            float stale = expectedStaleLevel;
            long expiresAt = staleExpiresAtMs;
            clearStaleExpectation();
            if (nowMs >= expiresAt) return false;
            return !hasChanged(guestLevel, stale, maxVolume);
        }
    }
}
