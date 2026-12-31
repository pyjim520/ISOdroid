package android.hardware.usb.gadget;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

// Compile-only signatures for the V1 interfaces on the tested ROM.
public interface IUsbGadget extends IInterface {
    int getInterfaceVersion() throws RemoteException;
    String getInterfaceHash() throws RemoteException;
    void getCurrentUsbFunctions(IUsbGadgetCallback callback, long id) throws RemoteException;
    void setCurrentUsbFunctions(long mask, IUsbGadgetCallback callback, long timeout, long id)
            throws RemoteException;

    abstract class Stub extends Binder implements IUsbGadget {
        public static IUsbGadget asInterface(IBinder binder) { throw new AssertionError(); }
    }
}
