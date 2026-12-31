package io.github.pyjim520.isodroid.usb;

import android.hardware.usb.gadget.IUsbGadget;
import android.hardware.usb.gadget.IUsbGadgetCallback;
import android.os.IBinder;
import android.os.SystemClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Short-lived app_process entry point. Never loaded by the UI process. */
public final class GadgetClient extends IUsbGadgetCallback.Stub {
    private static final String HASH = "cb628c69682659911bca5c1d04042adba7f0de4b";
    private final long transaction = SystemClock.elapsedRealtime();
    private final CountDownLatch done = new CountDownLatch(1);
    private final long requested;
    private long functions;
    private int status;

    private GadgetClient(long requested) { this.requested = requested; }

    @Override public String getInterfaceHash() { return HASH; }
    @Override public int getInterfaceVersion() { return 1; }
    @Override public void getUsbSpeedCb(int speed, long id) {}
    @Override public void resetCb(int status, long id) {}

    @Override public void getCurrentUsbFunctionsCb(long mask, int result, long id) {
        if (requested == -1) reply(mask, result, id);
    }

    @Override public void setCurrentUsbFunctionsCb(long mask, int result, long id) {
        if (requested == mask) reply(mask, result, id);
    }

    private void reply(long mask, int result, long id) {
        if (transaction != id) return;
        functions = mask;
        status = result;
        done.countDown();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException();
        long mask;
        switch (args[0]) {
            case "get": mask = -1; break;
            case "none": mask = 0; break;
            case "restore": mask = 4; break;
            default: throw new IllegalArgumentException();
        }
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("checkService", String.class)
                .invoke(null, "android.hardware.usb.gadget.IUsbGadget/default");
        IUsbGadget api = IUsbGadget.Stub.asInterface(binder);
        if (api == null || api.getInterfaceVersion() != 1 || !HASH.equals(api.getInterfaceHash())) {
            throw new IllegalStateException("Unsupported USB Gadget HAL");
        }
        GadgetClient cb = new GadgetClient(mask);
        if (mask == -1) api.getCurrentUsbFunctions(cb, cb.transaction);
        else api.setCurrentUsbFunctions(mask, cb, 2500, cb.transaction);
        if (!cb.done.await(3800, TimeUnit.MILLISECONDS)) throw new TimeoutException("Gadget callback");
        System.out.println(cb.functions + ":" + cb.status);
        if (mask != -1 && cb.status != 0) System.exit(2);
    }
}
