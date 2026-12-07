package com.aguaviva.android.sftpstorageprovider;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import com.aguaviva.android.libssh2.Connection;
import com.aguaviva.android.libssh2.SFTP;
import com.aguaviva.android.libssh2.helpers;

import androidx.fragment.app.FragmentActivity;

import org.json.JSONException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;

public class ActivityTestConnection extends FragmentActivity {

    public static final String TAG = "ActivityTestConnection";

    public static final String FRAGTAG = "StorageProviderFragment";
    TextView textTerminal;
    ScrollView scrollView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_test_connection);
        textTerminal = (TextView)findViewById(R.id.textTerminal);
        scrollView = (ScrollView)findViewById(R.id.scrollView);

        Intent myIntent = getIntent(); // gets the previously created intent
        String connectionName = myIntent.getStringExtra("connection_name");

        Thread thread = new Thread() {
            public void run() {
                test(connectionName);
            }
        };
        thread.start();

        Button buttonBack = (Button) findViewById(R.id.buttonBack);
        buttonBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                thread.interrupt();
                finish();
            }
        });

    }

    private void logTerminal(String s) {
        runOnUiThread(new Runnable(){
            @Override
            public void run(){
                textTerminal.append(s);
                scrollView.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    void test(String connectionName) {

        Connection connection;

        try {
            connection = helpers.loadConnection(connectionName);
        } catch (JSONException e) {
            logTerminal("Can't parse connection settings: " + e.getMessage() + "\n");
            return;
        } catch (IOException e) {
            logTerminal("Can't load connection settings: " + e.getMessage() + "\n");
            return;
        }

        logTerminal(String.format("Resolving %s\n", connection.hostname));
        try {
            connection.hostname = InetAddress.getByName(connection.hostname).getHostAddress();
        } catch (UnknownHostException e) {
            logTerminal("Can't resolve host: " + e.getMessage() + "\n");
            return;
        }
        logTerminal(String.format("Resolved %s\n", connection.hostname));
        SFTP sftp = new SFTP();

        if (sftp.Connect(connection, false)) {
            logTerminal(String.format("Connected\n"));

            logTerminal(String.format("Fingerprint: %s\n", sftp.GetFingerprint()));

            logTerminal("Authenticating as " + connection.username + " with the selected private key\n");
            if (sftp.Auth()) {
                final boolean[] listingFailed = {false};
                sftp.ls("/", new SFTP.onGetFileListener() {
                    @Override
                    public boolean listen(String file) {
                        logTerminal(String.format("%s\n", file));
                        return true;
                    }

                    @Override
                    public void done() {

                    }

                    @Override
                    public void failed(String message) {
                        listingFailed[0] = true;
                        logTerminal("SFTP directory listing failed: " + message + "\n");
                    }
                });

                if (!listingFailed[0]) {
                    logTerminal("Authentication and SFTP check succeeded\n");
                }
            } else {
                logTerminal("Authentication/SFTP initialization failed: "
                        + sftp.getLastError() + "\n");
            }
            sftp.Disconnect();
        } else {
            logTerminal("Can't connect: " + sftp.getLastError() + "\n");
        }
    }
}
