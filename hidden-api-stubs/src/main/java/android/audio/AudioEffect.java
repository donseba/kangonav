package android.audio;

/**
 * Compile-time stub of the head unit's tone-control API (carservices boot jar, the same class the
 * unit's own EQ app com.hcn.autoeq drives the cd3313 sound chip with). Only the calls the launcher
 * uses; the real class is on the unit's boot class path.
 */
public class AudioEffect {
    private AudioEffect() {
        throw new RuntimeException("Stub!");
    }

    public static AudioEffect getInstance() {
        throw new RuntimeException("Stub!");
    }

    /** Bass, 0..14 (7 = flat); [value] is the unit's own "don't care". */
    public int setBassBoost(int level, int value) {
        throw new RuntimeException("Stub!");
    }

    /** Treble, 0..14 (7 = flat). */
    public int setTreble(int level, int value) {
        throw new RuntimeException("Stub!");
    }

    /** Loudness on (1) or off (0). */
    public int setLoud(int on) {
        throw new RuntimeException("Stub!");
    }

    /** Surround on (1) or off (0). */
    public int setSurround(int on) {
        throw new RuntimeException("Stub!");
    }

    /** Subwoofer output on (1) or off (0). */
    public int setSubWoofer(int on, int value) {
        throw new RuntimeException("Stub!");
    }

    /** Speaker levels 0..15: front left, front right, rear left, rear right. */
    public int setBalance(int frontLeft, int frontRight, int rearLeft, int rearRight) {
        throw new RuntimeException("Stub!");
    }

    /** Android's own left/right level, 0..1, which the EQ app sets along with the balance. */
    public void setMasterVolume(float left, float right) {
        throw new RuntimeException("Stub!");
    }
}
