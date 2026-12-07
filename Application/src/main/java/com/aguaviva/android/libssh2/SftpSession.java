package com.aguaviva.android.libssh2;

import static android.os.Build.VERSION.SDK_INT;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.storage.StorageManager;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public class SftpSession extends SFTP {
    private final HandlerThread mCallbackThread;
    private final Handler mHandler;

    public SftpSession() {
        mCallbackThread = new HandlerThread("SFTP proxy callbacks");
        mCallbackThread.start();
        mHandler = new Handler(mCallbackThread.getLooper());
    }

    public interface Listener {
        public void close();
    }
    private Listener listener;

    public ParcelFileDescriptor GetParcelFileDescriptor(Context context, StorageManager storageManager, String filename, String mode, Listener listener) throws IOException {
        if (!"r".equals(mode) && !"w".equals(mode) && !"wt".equals(mode)
                && !"wa".equals(mode) && !"rw".equals(mode) && !"rwt".equals(mode)) {
            throw new IOException("Unsupported open mode: " + mode);
        }
        if (SDK_INT >= Build.VERSION_CODES.O) {
            SftpFile mFile = getFileHandler(filename, mode);
            SftpProxyFileDescriptorCallback fd = new SftpProxyFileDescriptorCallback(
                    mFile, context, listener::close);
            try {
                return storageManager.openProxyFileDescriptor(
                        ParcelFileDescriptor.parseMode(mode),
                        fd,
                        mHandler);
            } catch (RuntimeException e) {
                try {
                    mFile.close();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
                throw new IOException("Unable to create remote file descriptor", e);
            }
        }
        return openStreamingPipe(filename, mode, listener);
    }

    private ParcelFileDescriptor openStreamingPipe(String filename, String mode, Listener listener)
            throws IOException {
        boolean readOnly = mode != null && mode.startsWith("r") && !mode.contains("w");
        boolean writeOnly = mode != null && mode.contains("w") && !mode.startsWith("r");
        if (!readOnly && !writeOnly) {
            throw new IOException("Read/write random access requires Android 8.0 or later");
        }

        SftpFile file = getFileHandler(filename, mode);
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createReliablePipe();
        } catch (IOException e) {
            try {
                file.close();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
        ParcelFileDescriptor clientEnd = readOnly ? pipe[0] : pipe[1];
        ParcelFileDescriptor workerEnd = readOnly ? pipe[1] : pipe[0];

        Thread transfer = new Thread(() -> {
            String failure = null;
            try {
                byte[] buffer = new byte[32 * 1024];
                if (readOnly) {
                    OutputStream output = new FileOutputStream(workerEnd.getFileDescriptor());
                    int count;
                    while ((count = file.read(buffer, buffer.length)) > 0) {
                        output.write(buffer, 0, count);
                    }
                    output.flush();
                } else {
                    InputStream input = new FileInputStream(workerEnd.getFileDescriptor());
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (count > 0) {
                            file.write(buffer, count);
                        }
                    }
                }
            } catch (IOException e) {
                failure = e.getMessage() == null ? "SFTP transfer failed" : e.getMessage();
            } finally {
                try {
                    file.close();
                } catch (IOException e) {
                    if (failure == null) {
                        failure = e.getMessage() == null ? "Unable to close remote file" : e.getMessage();
                    }
                }
                try {
                    if (failure == null) {
                        workerEnd.close();
                    } else {
                        workerEnd.closeWithError(failure);
                    }
                } catch (IOException ignored) {
                }
                if (listener != null) {
                    listener.close();
                }
            }
        }, "SFTP streaming transfer");
        try {
            transfer.start();
        } catch (RuntimeException e) {
            try {
                file.close();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            try {
                clientEnd.close();
                workerEnd.close();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            throw new IOException("Unable to start SFTP transfer", e);
        }
        return clientEnd;
    }
}
