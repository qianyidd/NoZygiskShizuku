package android.os;

/** Compile-only stub for hidden framework API android.os.IDeviceIdleController. */
public interface IDeviceIdleController extends IInterface {
    void addPowerSaveTempWhitelistApp(String name, long duration, int userId, String reason);

    void addPowerSaveTempWhitelistApp(String name, long duration, int userId, int reasonCode, String reason);

    abstract class Stub extends Binder implements IDeviceIdleController {
        public static IDeviceIdleController asInterface(IBinder obj) {
            throw new RuntimeException("STUB");
        }
    }
}
