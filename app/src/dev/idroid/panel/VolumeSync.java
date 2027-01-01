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
     * Tracks macOS iDroid Speakers isolation independently across the guest Bluetooth ACL
     * and Android's physical A2DP output route, plus one-shot stale-echo filtering when
     * returning to unpinned built-in speaker sync.
     */
    static final class MacSpeakerSync {
        private boolean guestBtActive;
        private boolean hostA2dpActive;
        private float expectedStaleLevel = -1f;

        synchronized boolean isolated() {
            return guestBtActive || hostA2dpActive;
        }

        /**
         * Updates guest ACL and physical Android A2DP route states.
         * Returns true only when isolation transitions from true to false.
         */
        synchronized boolean updateRoutes(boolean guestBt, boolean hostA2dp) {
            boolean wasIsolated = isolated();
            guestBtActive = guestBt;
            hostA2dpActive = hostA2dp;
            if (isolated()) expectedStaleLevel = -1f;
            return wasIsolated && !isolated();
        }

        /**
         * Records a single identifiable pre-transition speaker level that may still be in
         * flight when macOS Speaker is seeded with Android's live speaker volume. Any other
         * level (including immediate mute or user volume changes) is preserved immediately.
         */
        synchronized void onSeededAfterTransition(float priorGuestLevel, float seedLevel, int maxVolume) {
            if (priorGuestLevel >= 0f && hasChanged(priorGuestLevel, seedLevel, maxVolume)) {
                expectedStaleLevel = priorGuestLevel;
            } else {
                expectedStaleLevel = -1f;
            }
        }

        synchronized void clearStaleExpectation() {
            expectedStaleLevel = -1f;
        }

        /**
         * Consumes a single exact-match pre-transition stale echo. Any non-matching update
         * clears the expectation and returns false so real user edits apply immediately.
         */
        synchronized boolean consumeStaleEcho(float guestLevel, int maxVolume) {
            if (expectedStaleLevel < 0f) return false;
            float stale = expectedStaleLevel;
            expectedStaleLevel = -1f;
            return !hasChanged(guestLevel, stale, maxVolume);
        }
    }
}
