package io.nozygisk.shizuku.server;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

import moe.shizuku.server.IRemoteProcess;

/**
 * Minimal IRemoteProcess wrapper backed by java.lang.Process.
 */
public final class RemoteProcessHolder extends IRemoteProcess.Stub {

    private final Process process;
    private final IBinder.DeathRecipient deathRecipient;
    private final IBinder clientToken;
    private ParcelFileDescriptor inPfd;
    private ParcelFileDescriptor outPfd;
    private ParcelFileDescriptor errPfd;

    public RemoteProcessHolder(Process process, IBinder clientToken) {
        this.process = process;
        this.clientToken = clientToken;
        this.deathRecipient = this::destroy;
        if (clientToken != null) {
            try {
                clientToken.linkToDeath(deathRecipient, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public ParcelFileDescriptor getOutputStream() {
        if (outPfd == null) {
            outPfd = pipeToOutputStream(process.getOutputStream());
        }
        return outPfd;
    }

    @Override
    public ParcelFileDescriptor getInputStream() {
        if (inPfd == null) {
            inPfd = pipeFromInputStream(process.getInputStream());
        }
        return inPfd;
    }

    @Override
    public ParcelFileDescriptor getErrorStream() {
        if (errPfd == null) {
            errPfd = pipeFromInputStream(process.getErrorStream());
        }
        return errPfd;
    }

    @Override
    public int waitFor() {
        try {
            return process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    @Override
    public int exitValue() {
        return process.exitValue();
    }

    @Override
    public void destroy() {
        if (clientToken != null) {
            try {
                clientToken.unlinkToDeath(deathRecipient, 0);
            } catch (Throwable ignored) {
            }
        }
        try {
            process.destroy();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean alive() {
        return process.isAlive();
    }

    @Override
    public boolean waitForTimeout(long timeout, String unit) {
        try {
            return process.waitFor(timeout, TimeUnit.valueOf(unit));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static ParcelFileDescriptor pipeFromInputStream(InputStream is) {
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            Thread t = new Thread(() -> {
                try (ParcelFileDescriptor.AutoCloseOutputStream os =
                             new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) >= 0) {
                        os.write(buf, 0, n);
                    }
                    os.flush();
                } catch (IOException ignored) {
                }
            }, "RemoteProcess-In");
            t.setDaemon(true);
            t.start();
            return pipe[0];
        } catch (IOException e) {
            throw new IllegalStateException("createPipe failed: " + e.getMessage());
        }
    }

    private static ParcelFileDescriptor pipeToOutputStream(OutputStream os) {
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            Thread t = new Thread(() -> {
                try (ParcelFileDescriptor.AutoCloseInputStream is =
                             new ParcelFileDescriptor.AutoCloseInputStream(pipe[0])) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) >= 0) {
                        os.write(buf, 0, n);
                        os.flush();
                    }
                } catch (IOException ignored) {
                } finally {
                    try {
                        os.close();
                    } catch (IOException ignored) {
                    }
                }
            }, "RemoteProcess-Out");
            t.setDaemon(true);
            t.start();
            return pipe[1];
        } catch (IOException e) {
            throw new IllegalStateException("createPipe failed: " + e.getMessage());
        }
    }
}
