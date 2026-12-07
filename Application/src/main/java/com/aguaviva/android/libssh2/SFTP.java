package com.aguaviva.android.libssh2;

import java.io.FileNotFoundException;
import java.io.IOException;

public class SFTP extends SFTP_Auth{

    public SftpFile getFileHandler(String filename, String mode) throws FileNotFoundException {
        SftpFile mFile = new SftpFile();
        mFile.open(ssh2_sftp_session, getRoot() + filename, mode, this);
        return mFile;
    }

    public interface onGetFileListener {
        boolean listen(String file);
        void done();
        default void failed(String message) {}
    }
    public synchronized int ls(String path, onGetFileListener listener) {
        if (listener == null) {
            throw new IllegalArgumentException("A directory listener is required");
        }
        String pathname = getRoot() + path;

        int sftp_handle_id = Ssh2.opendir(ssh2_sftp_session, pathname);
        String failure = null;
        if (sftp_handle_id >= 0) {
            boolean finished = false;
            try {
                while (true) {
                    String entry = Ssh2.readdir(sftp_handle_id);
                    if (entry == null) {
                        failure = "Unable to read remote directory " + path
                                + ": " + getSftpErrorMessage();
                        break;
                    }
                    if (entry.isEmpty()) {
                        finished = true;
                        break;
                    }

                    if (entry.startsWith("l")) {
                        String[] fields = entry.split(" ", 4);
                        if (fields.length == 4) {
                            String linkPath = path.endsWith("/")
                                    ? path + fields[3] : path + "/" + fields[3];
                            try {
                                entry = stat(linkPath) + " " + fields[3];
                            } catch (FileNotFoundException ignored) {
                                // Keep the link entry when its target cannot be resolved.
                            }
                        }
                    }

                    if (!listener.listen(entry)) {
                        finished = true;
                        break;
                    }
                }
            } catch (RuntimeException e) {
                failure = "Unable to read remote directory " + path + ": "
                        + (e.getMessage() == null ? "unexpected SFTP error" : e.getMessage());
            } finally {
                if (Ssh2.closedir(sftp_handle_id) < 0 && failure == null) {
                    failure = "Unable to close remote directory " + path
                            + ": " + getSftpErrorMessage();
                }
            }
            if (failure == null && !finished) {
                failure = "Unable to read remote directory " + path;
            }
        } else {
            failure = "Unable to open remote directory " + path + ": " + getSftpErrorMessage();
        }
        if (failure == null) {
            listener.done();
        } else {
            listener.failed(failure);
        }

        return getLastErrorNum();
    }

    public synchronized String stat(String path) throws FileNotFoundException {
        String res = Ssh2.sftp_stat(ssh2_sftp_session, getRoot() + path);
        if (res == null || res.startsWith("*")) {
            String error = getLastError();
            throw new FileNotFoundException(error == null || error.trim().isEmpty()
                    ? "Unable to read remote file metadata"
                    : error);
        }
        return res;
    }

    private String getSftpErrorMessage() {
        String error = getLastError();
        return error == null || error.trim().isEmpty()
                ? "SFTP error code " + getSftpLastError()
                : error;
    }

    public synchronized int exec(String command) {
        return Ssh2.exec(ssh2_session_id, command);
    }

    public synchronized int rename(String currentName, String newName) {
        return Ssh2.rename( ssh2_sftp_session, getRoot() + currentName, getRoot() + newName );
    }

    public synchronized int cp(String source, String target) {
        String command = String.format("cp -- %s %s",
                shellEscape(getRoot() + source),
                shellEscape(getRoot() + target));
        return exec(command);
    }

    public synchronized int rm(String file) {
        String path = connection.root + file;
        String command = String.format("rm -f -- %s", shellEscape(path));
        return exec(command);
    }

    public synchronized int mkdir(String path) {
        String command = String.format("mkdir -p -- %s", shellEscape(getRoot() + path));
        return exec(command);
    }

    public synchronized int createFile(String path) throws FileNotFoundException {
        SftpFile file = getFileHandler(path, "w");
        try {
            file.close();
            return 0;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    private static String shellEscape(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
