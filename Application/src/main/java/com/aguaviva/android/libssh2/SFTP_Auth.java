package com.aguaviva.android.libssh2;

import android.util.Base64;
import android.util.Log;

import org.json.JSONException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;

public class SFTP_Auth {
    private static final String TAG = "MyCloudProvider-Auth";
    public int ssh2_session_id = -1;
    public int ssh2_sftp_session = -1;
    Connection connection;
    private String lastErrorMessage = "";

    public boolean Connect(Connection connection, boolean authenticate) {
        lastErrorMessage = "";
        // bail out if already connected
        if (ssh2_session_id >= 0) {
            if (hasSameConnection(connection)) {
                Log.i(TAG, String.format("Already connected %d %d", ssh2_session_id, ssh2_sftp_session));
                return true;
            } else {
                Disconnect();
            }
        }

        this.connection = connection;

        ssh2_session_id = Ssh2.session_connect(connection.hostname, connection.port);
        if (ssh2_session_id < 0) {
            Log.e(TAG, String.format("Error session_connect %s", getLastError()));
            return false;
        }

        int blocking = Ssh2.session_get_blocking(ssh2_session_id);
        Ssh2.session_set_blocking(ssh2_session_id, 1);

        if (authenticate) {
            if (Auth()) {
                return true;
            } else {
                Disconnect();
                return false;
            }
        }

        return true;
    }

    private boolean hasSameConnection(Connection other) {
        return connection != null && other != null
                && connection.hostname != null
                && connection.hostname.equals(other.hostname)
                && connection.port == other.port
                && Objects.equals(connection.username, other.username)
                && Objects.equals(connection.keyname, other.keyname)
                && Objects.equals(connection.root, other.root);
    }

    public boolean Connect(String connectionName, boolean authenticate) {
        Log.i(TAG, String.format("Connecting Begin: %s", connectionName));

        Connection connection;
        try {
            connection = helpers.loadConnection(connectionName);
        } catch (JSONException e) {
            lastErrorMessage = "Connection settings are invalid: " + e.getMessage();
            Log.e(TAG, lastErrorMessage, e);
            return false;
        } catch (IOException e) {
            lastErrorMessage = "Unable to load connection settings: " + e.getMessage();
            Log.e(TAG, lastErrorMessage, e);
            return false;
        }

        Log.i(TAG, String.format("Resolving %s", connection.hostname));
        try {
            connection.hostname = InetAddress.getByName(connection.hostname).getHostAddress();
        } catch (UnknownHostException e) {
            lastErrorMessage = "Unable to resolve host " + connection.hostname;
            Log.e(TAG, lastErrorMessage, e);
            return false;
        }
        Log.i(TAG, String.format("Resolved %s", connection.hostname));

        boolean res =  Connect(connection, authenticate);
        Log.i(TAG, String.format("Connecting End: %s  res: %s", connectionName, res?"OK":"Error"));
        return res;
    }

    public boolean Disconnect() {
        if (ssh2_session_id<0) {
            Log.w(TAG, "Error session_disconnect: Already disconnected");
            return false;
        }

        sftp_shutdown();
        int sessionId = ssh2_session_id;
        ssh2_session_id = -1;

        if (Ssh2.session_disconnect(sessionId) <0) {
            Log.w(TAG, "Error session_disconnect " + sessionId);
            return false;
        }

        return true;
    }

    public String GetFingerprint() {
        byte[] hash = Ssh2.get_host_key_hash(ssh2_session_id);
        String fingerprint = new String(Base64.encode(hash, hash.length));
        return fingerprint;
    }

    public boolean Auth() {
        lastErrorMessage = "";
        if (connection == null) {
            lastErrorMessage = "Connection settings are not available for authentication";
            return false;
        }
        if (ssh2_session_id < 0) {
            lastErrorMessage = "No SSH session is available for authentication";
            return false;
        }
        String privKeyPath = helpers.GetPrivateKeyFilename(connection.keyname);
        final String pubKeyPath;
        try {
            pubKeyPath = helpers.GetPublicKeyFilename(connection.keyname);
        } catch (IOException e) {
            lastErrorMessage = "Unable to derive the public key from the saved private key: "
                    + e.getMessage();
            Log.e(TAG, lastErrorMessage, e);
            return false;
        }
        String authMethods = Ssh2.session_auth_methods(ssh2_session_id, connection.username);
        int res = Ssh2.session_auth(
                ssh2_session_id, connection.username, pubKeyPath, privKeyPath, "");
        if (res < 0) {
            String sessionError = getSessionErrorMessage();
            StringBuilder message = new StringBuilder("Public-key authentication failed")
                    .append(" (libssh2 error ").append(res)
                    .append(", session error ")
                    .append(Ssh2.session_last_errorno(ssh2_session_id)).append(")");
            if (!sessionError.isEmpty()) {
                message.append(": ").append(sessionError);
            }
            if (authMethods != null && !authMethods.trim().isEmpty()) {
                message.append(". Server-advertised authentication methods: ")
                        .append(authMethods);
            }
            lastErrorMessage = message.toString();
            Log.e(TAG, lastErrorMessage);
            return false;
        }

        if (sftp_init()==false) {
            String sessionError = getSessionErrorMessage();
            lastErrorMessage = "SSH authentication succeeded, but SFTP initialization failed"
                    + (sessionError.isEmpty() ? "" : ": " + sessionError);
            return false;
        }

        return true;
    }

    private boolean sftp_init() {
        ssh2_sftp_session = Ssh2.sftp_init(ssh2_session_id);
        if (ssh2_sftp_session < 0) {
            Log.i(TAG, String.format("Error sftp_init: %s", getSessionErrorMessage()));
            return false;
        }
        return true;
    }

    private String getSessionErrorMessage() {
        String message = Ssh2.session_last_error(ssh2_session_id);
        return message == null ? "" : message.trim();
    }

    private boolean sftp_shutdown() {
        if (ssh2_sftp_session < 0) {
            Log.w(TAG, "Error sftp_shutdown: Already shutdown");
            return false;
        }

        int sftpSessionId = ssh2_sftp_session;
        ssh2_sftp_session = -1;
        if (Ssh2.sftp_shutdown(sftpSessionId) < 0) {
            Log.w(TAG, "Error sftp_shutdown " + sftpSessionId);
            return false;
        }
        return true;
    }

    public String getRoot() { return connection.root; }
    public String getLastError() {
        if (!lastErrorMessage.isEmpty()) {
            return lastErrorMessage;
        }
        if (ssh2_session_id < 0) {
            return "SFTP session is disconnected";
        }
        return Ssh2.session_last_error(ssh2_session_id);
    }
    public int getLastErrorNum() {
        return Ssh2.session_last_errorno(ssh2_session_id);
    }
    public int getSftpLastError() {
        return Ssh2.sftp_last_error(ssh2_sftp_session);
    }
}
