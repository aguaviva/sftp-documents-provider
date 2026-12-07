package com.aguaviva.android.libssh2;

import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;

public class SftpFile {
    Object lock;
    private static final String TAG = "SftpFile";
    String filename;
    long bytes_read = 0;
    long bytes_written = 0;
    int ssh2_sftp_session = -1;
    int sftp_handle_id = -1;


    public void open(int ssh2_sftp_session, String filename, String mode, Object lock) throws FileNotFoundException {
        this.lock = lock;
        this.filename = filename;
        this.ssh2_sftp_session = ssh2_sftp_session;

        Log.v(TAG, "open " + mode + ": " + filename);
        if (mode == null) {
            throw new FileNotFoundException("Open mode is null");
        }
        int flags;
        switch (mode) {
            case "r":
                flags = Ssh2.LIBSSH2_FXF_READ;
                break;
            case "w":
            case "wt":
                flags = Ssh2.LIBSSH2_FXF_WRITE | Ssh2.LIBSSH2_FXF_CREAT
                        | Ssh2.LIBSSH2_FXF_TRUNC;
                break;
            case "wa":
                flags = Ssh2.LIBSSH2_FXF_WRITE | Ssh2.LIBSSH2_FXF_CREAT
                        | Ssh2.LIBSSH2_FXF_APPEND;
                break;
            case "rw":
                flags = Ssh2.LIBSSH2_FXF_READ | Ssh2.LIBSSH2_FXF_WRITE
                        | Ssh2.LIBSSH2_FXF_CREAT;
                break;
            case "rwt":
                flags = Ssh2.LIBSSH2_FXF_READ | Ssh2.LIBSSH2_FXF_WRITE
                        | Ssh2.LIBSSH2_FXF_CREAT | Ssh2.LIBSSH2_FXF_TRUNC;
                break;
            default:
            throw new FileNotFoundException("Unsupported open mode: " + mode);
        }

        int permissions_flags =
            Ssh2.LIBSSH2_SFTP_S_IRUSR |
            Ssh2.LIBSSH2_SFTP_S_IWUSR |
            Ssh2.LIBSSH2_SFTP_S_IRGRP |
            Ssh2.LIBSSH2_SFTP_S_IWGRP;

        synchronized (lock) {
            sftp_handle_id = Ssh2.openfile(ssh2_sftp_session, filename, flags, permissions_flags);
            if (sftp_handle_id < 0) {
                Log.e(TAG, "open " + filename);
                throw new FileNotFoundException(Ssh2.session_last_error(ssh2_sftp_session));
            }
        }
    }

    public void close() throws IOException {
        Log.v(TAG, "close: " + filename + "  ( r: " + bytes_read + " w: " + bytes_written+" )");

        int res = 0;

        synchronized (lock) {
            res = Ssh2.closefile(sftp_handle_id);
            sftp_handle_id = -1;

            if ( res < 0) {
                Log.e(TAG, "close " + filename);
                throwIOException();
            }
        }

    }
    public void seek(long offset) throws IOException {
        int res = 0;

        synchronized (lock) {
            res = Ssh2.seekfile(sftp_handle_id, offset);
            if ( res < 0) {
                Log.e(TAG, "seek " + filename);
                throwIOException();
            }
        }
    }
    public long size() throws IOException {
        String stat;

        synchronized (lock) {
            stat = Ssh2.sftp_stat(ssh2_sftp_session, filename);
            if (stat == null || stat.startsWith("*")) {
                throwIOException();
            }
        }

        String p[] = stat.trim().split("\\s+", 4);
        if (p.length < 3) {
            throwIOException();
        }
        try {
            long size = Long.parseLong(p[2]);
            if (size < 0) {
                throw new NumberFormatException("Negative remote file size");
            }
            return size;
        } catch (NumberFormatException e) {
            throw new IOException("Invalid remote file size", e);
        }
    }
    public int read(byte[] buffer, int length) throws IOException {
        int offset = 0;
        synchronized (lock) {
            while (length > 0) {
                int bytes_read = Ssh2.readfile(sftp_handle_id, buffer, offset, length);
                if (bytes_read < 0) {
                    throwIOException();
                } else if (bytes_read==0) {
                    break;
                }

                offset += bytes_read;
                length -= bytes_read;
            }
        }

        bytes_read += offset;

        return offset;
    }
    public int write(byte[] buffer, int length) throws IOException {
        int offset = 0;
        synchronized (lock) {
            while (length > 0) {
                int bytes_written = Ssh2.writefile(sftp_handle_id, buffer, offset, length);
                if (bytes_written < 0) {
                    throwIOException();
                } else if (bytes_written == 0) {
                    throw new IOException("Remote write made no progress");
                }
                offset += bytes_written;
                length -= bytes_written;
            }
        }
        bytes_written += offset;

        return offset;
    }

    public void sync() throws IOException {
        synchronized (lock) {
            if (Ssh2.fsyncfile(sftp_handle_id) < 0) {
                throwIOException();
            }
        }
    }

    private String throwIOException() throws IOException {
        throw new IOException(Ssh2.session_last_error(ssh2_sftp_session));
    }
}
