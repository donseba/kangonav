package android.radio;

/**
 * Stub of the HCN framework class the native radio reports its state with.
 * Only compiled against; on the head unit the real framework class runs. Fields as decompiled from
 * com.hcn.autoradio. mFreq is in 10 kHz units (9550 = 95.5 MHz FM); mPSname is the RDS station
 * name, mRTtype the radio text.
 */
public class RadioInfo {
    public int mFreq;
    public int mScanType;
    public boolean mIsStereo;
    public boolean mIsLocal;
    public String mUiBand;
    public int mIndexof;
    public String mPSname;
    public String mRTtype;
    public String mRDSstate;
    public String mPTYtype;
}
