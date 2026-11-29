package android.carstatus;

/**
 * Compile-time stub of the head unit's car status (carservices boot jar): what the unit reads from
 * the car's wires. The maker's CAN app (com.hcn.autocan, Util.isHeadlightOn) uses it as below. Only
 * the calls the launcher uses; the real class is on the unit's boot class path.
 */
public class CarStatus {
    public CarStatus() {
        throw new RuntimeException("Stub!");
    }

    /** True while the car's lights are on: one wire, the same for side light, dipped and main beam. */
    public boolean getHeadLightStatus() {
        throw new RuntimeException("Stub!");
    }
}
