package android.content;

import android.os.Bundle;
import android.os.IInterface;
import android.os.RemoteException;

/** Compile-only stub for hidden framework API android.content.IContentProvider. */
public interface IContentProvider extends IInterface {
    Bundle call(String callingPkg, String method, String arg, Bundle extras)
            throws RemoteException;

    Bundle call(String callingPkg, String authority, String method, String arg, Bundle extras)
            throws RemoteException;

    Bundle call(String callingPkg, String featureId, String authority, String method, String arg, Bundle extras)
            throws RemoteException;

    Bundle call(AttributionSource attributionSource, String authority, String method, String arg, Bundle extras)
            throws RemoteException;
}
