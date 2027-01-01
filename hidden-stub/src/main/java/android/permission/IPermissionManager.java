package android.permission;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-only stub for hidden framework API android.permission.IPermissionManager. */
public interface IPermissionManager extends IInterface {
    int checkUidPermission(String permName, int uid) throws RemoteException;

    abstract class Stub extends Binder implements IPermissionManager {
        public static IPermissionManager asInterface(IBinder obj) {
            throw new RuntimeException("STUB");
        }
    }
}
