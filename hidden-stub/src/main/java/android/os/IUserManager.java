package android.os;

import android.content.pm.UserInfo;
import java.util.List;

/** Compile-only stub for hidden framework API android.os.IUserManager. */
public interface IUserManager extends IInterface {
    List<UserInfo> getUsers(boolean excludeDying) throws RemoteException;

    List<UserInfo> getUsers(boolean excludePartial, boolean excludeDying, boolean excludePreCreated)
            throws RemoteException;

    abstract class Stub extends Binder implements IUserManager {
        public static IUserManager asInterface(IBinder obj) {
            throw new RuntimeException("STUB");
        }
    }
}
