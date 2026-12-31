package android.hardware.usb.gadget;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

// Compile-only signatures for the V1 interfaces on the tested ROM.
public interface IUsbGadgetCallback extends IInterface {
    int getInterfaceVersion();
    String getInterfaceHash();
    void getCurrentUsbFunctionsCb(long functions, int status, long id);
    void setCurrentUsbFunctionsCb(long functions, int status, long id);
    void getUsbSpeedCb(int speed, long id);
    void resetCb(int status, long id);

    abstract class Stub extends Binder implements IUsbGadgetCallback {
        @Override public IBinder asBinder() { return this; }
    }
}
