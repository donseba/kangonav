package android.radio;

/**
 * Stub of the HCN framework class that controls the FM/AM tuner. Only
 * compiled against (compileOnly); on the head unit the real framework class runs. Signatures as
 * decompiled from com.hcn.autoradio; the bodies are never used.
 */
public class RadioPlayer {
    public static final String ACTION_TA_MESSAGE = "radio.RadioPlayer.TA_MESSAGE";
    public static final String EXTRA_KEY_MESSAGE = "radio.RadioPlayer.extra.KEY_EVENT";
    public static final int EVENT_STATE = 1;
    public static final int EVENT_SCAN_DONE = 2;
    public static final int EVENT_RDS_STATE = 4;
    public static final int EVENT_LIST_CHANGED = 7;
    public static final int EVENT_PS_DONE = 8;
    public static final int EVENT_PTY_TYPE = 34;
    public static final int EVENT_PS_MESSAGE = 38;
    public static final int EVENT_RT_MESSAGE = 41;

    public enum BAND {
        FM1(0, 0), FM2(0, 1), FM3(0, 2), FM4(0, 3),
        AM1(1, 0), AM2(1, 1), AM3(1, 2), AM4(1, 3);

        final int band;
        final int index;

        BAND(int band, int index) {
            this.band = band;
            this.index = index;
        }

        public int getValue() {
            return (this.band << 8) + this.index;
        }
    }

    public interface OnEventListener {
        void onEvent(int event, RadioInfo info);

        void onEvent(int event, String message);
    }

    public static RadioPlayer getRadioPlayer() {
        throw new RuntimeException("Stub!");
    }

    public static boolean hasRadiomodule() {
        throw new RuntimeException("Stub!");
    }

    public void setOnEventListener(OnEventListener l) {
        throw new RuntimeException("Stub!");
    }

    public int getFreq() {
        throw new RuntimeException("Stub!");
    }

    public RadioInfo getRadioInfo() {
        throw new RuntimeException("Stub!");
    }

    public BAND getUiband() {
        throw new RuntimeException("Stub!");
    }

    public int getRegion() {
        throw new RuntimeException("Stub!");
    }

    public void setRegion(int region) {
        throw new RuntimeException("Stub!");
    }

    public int[] getPreset(BAND band) {
        throw new RuntimeException("Stub!");
    }

    public void setPreset(BAND band, int[] presets) {
        throw new RuntimeException("Stub!");
    }

    public void setUibandIndexFreq(BAND band, int index, int freq) {
        throw new RuntimeException("Stub!");
    }

    public void seekUp(BAND band) {
        throw new RuntimeException("Stub!");
    }

    public void seekDown(BAND band) {
        throw new RuntimeException("Stub!");
    }

    public void seekPlay(BAND band) {
        throw new RuntimeException("Stub!");
    }

    public void autoScan(BAND band, int total) {
        throw new RuntimeException("Stub!");
    }

    public void presetScan(int i) {
        throw new RuntimeException("Stub!");
    }

    public int next() {
        throw new RuntimeException("Stub!");
    }

    public int prev() {
        throw new RuntimeException("Stub!");
    }

    public int stepUp() {
        throw new RuntimeException("Stub!");
    }

    public int stepDown() {
        throw new RuntimeException("Stub!");
    }

    public void local(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public void stereo(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public void setMute(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public void setRadioMute(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public boolean getRadioMute() {
        throw new RuntimeException("Stub!");
    }

    public void setFMRssiThreshold(int v) {
        throw new RuntimeException("Stub!");
    }

    public void setAMRssiThreshold(int v) {
        throw new RuntimeException("Stub!");
    }

    public void setAF(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public void setTA(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public void setEON(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public void setREG(boolean on) {
        throw new RuntimeException("Stub!");
    }

    public void setPTY(int pty) {
        throw new RuntimeException("Stub!");
    }
}
