/*
 * Copyright (C) 2013 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */


package com.aguaviva.android.sftpstorageprovider;

import static android.os.Build.VERSION.SDK_INT;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.storage.StorageManager;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.util.Log;
import android.webkit.MimeTypeMap;

import com.aguaviva.android.libssh2.Connection;
import com.aguaviva.android.libssh2.SFTP;
import com.aguaviva.android.libssh2.SftpSession;
import com.aguaviva.android.libssh2.helpers;
import com.aguaviva.android.libssh2.Ssh2;
//import com.example.android.common.logger.Log;

import org.json.JSONException;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages documents and exposes them to the Android system for sharing.
 */
public class MyCloudProvider extends DocumentsProvider {
    private static final String TAG = "MyCloudProvider";

    // Use these as the default columns to return information about a root if no specific
    // columns are requested in a query.
    private static final String[] DEFAULT_ROOT_PROJECTION = new String[]{
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES
    };

    // Use these as the default columns to return information about a document if no specific
    // columns are requested in a query.
    private static final String[] DEFAULT_DOCUMENT_PROJECTION = new String[]{
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
    };

    private volatile String currentConnectionName = "";
    private String connectionErrorName;
    private String connectionError;
    private final Set<String> pendingConnectionDocumentIds = new HashSet<>();
    private SftpSession sftp_session = null;
    private StorageManager mStorageManager;

    class CacheEntry {
        public List<String> files = new ArrayList<>();
        public volatile boolean loading = true;
        public volatile String error = null;
    }

    private static final class RemoteDocument {
        final String filename;
        final String mimeType;
        final long size;
        final long lastModified;
        final int flags;

        RemoteDocument(String filename, String mimeType, long size, long lastModified, int flags) {
            this.filename = filename;
            this.mimeType = mimeType;
            this.size = size;
            this.lastModified = lastModified;
            this.flags = flags;
        }
    }

    private void clearDirectoryCache() {
        synchronized (cache_ls) {
            cache_ls.clear();
        }
    }

    private static final class QueryOptions {
        String[] sortColumns = new String[0];
        boolean descending;
        int offset;
        int limit = Integer.MAX_VALUE;
    }

    ConcurrentHashMap<String, CacheEntry> cache_ls = new ConcurrentHashMap<>();
    private static final int LISTING_PROGRESS_NOTIFY_INTERVAL = 25;

    @Override
    public boolean onCreate() {
        Log.v(TAG, "onCreate");
        final Context context = getContext();
        mStorageManager = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);

        helpers.Init(getContext());

        Ssh2.init_ssh();

        if (sftp_session==null)
            sftp_session = new SftpSession();

        return true;
    }

    public static final int SSH_CONNECTED = 0;
    public static final int SSH_DISCONNECTED = 1;
    public static final int SSH_CONNECTING = 2;
    private volatile int ssh_state = SSH_DISCONNECTED;

    private MatrixCursor loadingCursor(Uri notificationUri, String[] projection, String message) {
        MatrixCursor result = new MatrixCursor(resolveDocumentProjection(projection)) {
            @Override
            public Bundle getExtras() {
                Bundle bundle = new Bundle();
                bundle.putBoolean(DocumentsContract.EXTRA_LOADING, true);
                bundle.putString(DocumentsContract.EXTRA_INFO, message);
                return bundle;
            }
        };

        result.setNotificationUri(getContext().getContentResolver(), notificationUri);
        return result;
    }

    private MatrixCursor connectingMatrixCursor(String documentId, String[] projection,
                                                boolean childListing) {
        Uri notificationUri = childListing
                ? DocumentsContract.buildChildDocumentsUri(
                        BuildConfig.DOCUMENTS_AUTHORITY, documentId)
                : DocumentsContract.buildDocumentUri(
                        BuildConfig.DOCUMENTS_AUTHORITY, documentId);
        return loadingCursor(
                notificationUri,
                projection,
                getContext().getString(R.string.sftp_connecting));
    }

    private MatrixCursor connectionErrorCursor(String documentId, String[] projection,
                                               boolean childListing, String message) {
        Uri notificationUri = childListing
                ? DocumentsContract.buildChildDocumentsUri(
                        BuildConfig.DOCUMENTS_AUTHORITY, documentId)
                : DocumentsContract.buildDocumentUri(
                        BuildConfig.DOCUMENTS_AUTHORITY, documentId);
        MatrixCursor result = new MatrixCursor(resolveDocumentProjection(projection)) {
            @Override
            public Bundle getExtras() {
                Bundle bundle = new Bundle();
                bundle.putBoolean(DocumentsContract.EXTRA_LOADING, false);
                bundle.putString(DocumentsContract.EXTRA_ERROR, message);
                bundle.putString(DocumentsContract.EXTRA_INFO, message);
                return bundle;
            }
        };
        result.setNotificationUri(getContext().getContentResolver(), notificationUri);
        return result;
    }

    private void notifyConnectionWaiters() {
        Set<String> documentIds;
        synchronized (this) {
            documentIds = new HashSet<>(pendingConnectionDocumentIds);
            pendingConnectionDocumentIds.clear();
        }
        for (String documentId : documentIds) {
            getContext().getContentResolver().notifyChange(
                    DocumentsContract.buildDocumentUri(
                            BuildConfig.DOCUMENTS_AUTHORITY, documentId), null);
            notifyChildrenChanged(documentId);
        }
    }

    private void notifyChildrenChanged(String parentDocumentId) {
        Uri uri = DocumentsContract.buildChildDocumentsUri(
                BuildConfig.DOCUMENTS_AUTHORITY, parentDocumentId);
        getContext().getContentResolver().notifyChange(uri, null);
    }

    private static void addColumn(MatrixCursor cursor, MatrixCursor.RowBuilder row,
                                  String column, Object value) {
        int index = cursor.getColumnIndex(column);
        if (index >= 0) {
            row.add(column, value);
        }
    }

    private void validateDocumentId(String documentId) throws FileNotFoundException {
        if (documentId == null || documentId.isEmpty() || documentId.indexOf('\0') >= 0) {
            throw new FileNotFoundException("Invalid document ID");
        }
        String connectionName = getConnectionNameFrom(documentId);
        if (connectionName.isEmpty() || ".".equals(connectionName)
                || "..".equals(connectionName)) {
            throw new FileNotFoundException("Invalid document ID");
        }
        for (String part : getRemotePath(documentId).split("/")) {
            if (".".equals(part) || "..".equals(part)) {
                throw new FileNotFoundException("Invalid document path");
            }
        }
    }

    private static void validateDisplayName(String displayName) throws FileNotFoundException {
        if (displayName == null || displayName.isEmpty()
                || displayName.indexOf('/') >= 0 || displayName.indexOf('\0') >= 0
                || ".".equals(displayName) || "..".equals(displayName)) {
            throw new FileNotFoundException("Invalid document name");
        }
    }

    private void ensureConnected(String documentId) throws FileNotFoundException {
        validateDocumentId(documentId);
        String connectionName = getConnectionNameFrom(documentId);
        synchronized (this) {
            if (SSH_CONNECTED == ssh_state && connectionName.equals(currentConnectionName)) {
                return;
            }
            if (SSH_CONNECTING == ssh_state) {
                throw new FileNotFoundException("Connection to " + connectionName + " is still being established");
            }
            if (!currentConnectionName.isEmpty()
                    && !connectionName.equals(currentConnectionName)) {
                sftp_session.Disconnect();
                currentConnectionName = "";
                clearDirectoryCache();
            }
            ssh_state = SSH_CONNECTING;
        }
        try {
            if (!sftp_session.Connect(connectionName, true)) {
                String message = "Unable to connect to " + connectionName + ": "
                        + sftp_session.getLastError();
                synchronized (this) {
                    ssh_state = SSH_DISCONNECTED;
                    currentConnectionName = "";
                    connectionErrorName = connectionName;
                    connectionError = message;
                }
                notifyConnectionWaiters();
                throw new FileNotFoundException(message);
            }
            synchronized (this) {
                ssh_state = SSH_CONNECTED;
                currentConnectionName = connectionName;
                connectionErrorName = null;
                connectionError = null;
            }
            notifyConnectionWaiters();
        } catch (RuntimeException e) {
            synchronized (this) {
                ssh_state = SSH_DISCONNECTED;
                currentConnectionName = "";
                connectionErrorName = connectionName;
                connectionError = "Unable to connect to " + connectionName + ": "
                        + (e.getMessage() == null ? "unexpected connection error" : e.getMessage());
            }
            notifyConnectionWaiters();
            throw new FileNotFoundException(connectionError);
        }
    }

    private MatrixCursor connectIfNecessary(String documentId, String[] projection,
                                            boolean childListing) throws FileNotFoundException {
        validateDocumentId(documentId);
        synchronized (this) {

            if (ssh_state == SSH_CONNECTING ) {
                pendingConnectionDocumentIds.add(documentId);
                return connectingMatrixCursor(documentId, projection, childListing);
            }

            String connectionName = getConnectionNameFrom(documentId);
            if (currentConnectionName.equals(connectionName) == false) {
                if (currentConnectionName.equals("")==false) {
                    sftp_session.Disconnect();
                    currentConnectionName = "";
                    clearDirectoryCache();
                }
                ssh_state = SSH_DISCONNECTED;
            }

            if (ssh_state == SSH_CONNECTED)
                return null;

            if (connectionName.equals(connectionErrorName) && connectionError != null) {
                String message = connectionError;
                connectionErrorName = null;
                connectionError = null;
                return connectionErrorCursor(documentId, projection, childListing, message);
            }

            ssh_state = SSH_CONNECTING;
            pendingConnectionDocumentIds.add(documentId);

            MatrixCursor result = connectingMatrixCursor(documentId, projection, childListing);

            new Thread() {
                public void run() {
                    try {
                        if (!sftp_session.Connect(connectionName, true)) {
                            synchronized (MyCloudProvider.this) {
                                ssh_state = SSH_DISCONNECTED;
                                currentConnectionName = "";
                                connectionErrorName = connectionName;
                                connectionError = "Unable to connect to " + connectionName + ": "
                                        + sftp_session.getLastError();
                            }
                        } else {
                            synchronized (MyCloudProvider.this) {
                                ssh_state = SSH_CONNECTED;
                                currentConnectionName = connectionName;
                                connectionErrorName = null;
                                connectionError = null;
                            }
                        }
                    } catch (RuntimeException e) {
                        Log.e(TAG, "Failed to connect to " + connectionName, e);
                        synchronized (MyCloudProvider.this) {
                            ssh_state = SSH_DISCONNECTED;
                            currentConnectionName = "";
                            connectionErrorName = connectionName;
                            connectionError = "Unable to connect to " + connectionName + ": "
                                    + (e.getMessage() == null
                                            ? "unexpected connection error" : e.getMessage());
                        }
                    }
                    notifyConnectionWaiters();
                }
            }.start();

            return result;
        }
    }

    // BEGIN_INCLUDE(query_roots)
    @Override
    public Cursor queryRoots(String[] projection) throws FileNotFoundException {
        Log.v(TAG, "Begin queryRoots");

        final MatrixCursor result = new MatrixCursor(resolveRootProjection(projection));

        // If user is not logged in, return an empty root cursor.  This removes our provider from
        // the list entirely.
        if (!isUserLoggedIn()) {
            return result;
        }

        File[] connections = helpers.getFilesConnections();
        for(int i=0;i<connections.length;i++) {

            Connection connection = null;
            String connectionName = connections[i].getName();
            Log.v(TAG, String.valueOf(i) + " - " + connectionName);
            try {
                connection = helpers.loadConnection(connectionName);
            } catch (IOException e) {
                Log.e(TAG, "Unable to load connection " + connectionName, e);
                continue;
            } catch (JSONException e) {
                Log.e(TAG, "Invalid connection settings for " + connectionName, e);
                continue;
            }

            final MatrixCursor.RowBuilder row = result.newRow();
            addColumn(result, row, Root.COLUMN_ROOT_ID, connectionName);
            addColumn(result, row, Root.COLUMN_MIME_TYPES, Document.MIME_TYPE_DIR);
            addColumn(result, row, Root.COLUMN_TITLE, getContext().getString(R.string.app_name));
            addColumn(result, row, Root.COLUMN_SUMMARY, connectionName);
            addColumn(result, row, Root.COLUMN_DOCUMENT_ID, connectionName);
            addColumn(result, row, Root.COLUMN_ICON, R.drawable.ic_launcher);

            if (SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                addColumn(result, row, Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE
                        //| Root.FLAG_SUPPORTS_RECENTS
                        //| Root.FLAG_SUPPORTS_SEARCH
                );
            } else {
                addColumn(result, row, Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE |
                        //Root.FLAG_SUPPORTS_RECENTS |
                        //Root.FLAG_SUPPORTS_SEARCH |
                        Root.FLAG_SUPPORTS_IS_CHILD);
            }
        }

        Log.v(TAG, "End queryRoots");
        Log.v(TAG, "");
        return result;
    }
    // END_INCLUDE(query_roots)

    private String getRemotePath(String documentId) {
        int l = documentId.indexOf("/");
        if (l>=0) {
            String remotePath = documentId.substring(l);
            //assert(documentId.startsWith(currentConnectionName));
            return remotePath;
        }

        return "";
    }

    private String getConnectionNameFrom(String documentId) {
        int l = documentId.indexOf("/");
        if (l>=0) {
            String connectionName = documentId.substring(0, l);
            return connectionName;
        }

        return documentId;
    }

    private String getParent(String documentId) {
        int l = documentId.lastIndexOf("/");
        if (l < 0) {
            return documentId;
        }
        String parentId = documentId.substring(0, l);
        return parentId;
    }

    private String getFilename(String documentId) {
        int l = documentId.lastIndexOf("/");
        String filenameId = documentId.substring(l+1);
        return filenameId;
    }

    private void notifyChange(String documentId) {
        getContext().getContentResolver().notifyChange(
                DocumentsContract.buildDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, documentId), null);
        notifyChildrenChanged(documentId);
        synchronized (cache_ls) {
            cache_ls.remove(documentId);
        }
    }

    // BEGIN_INCLUDE(query_document)
    @Override
    public Cursor queryDocument(String documentId, String[] projection)
            throws FileNotFoundException {

        validateDocumentId(documentId);
        synchronized(this) {
            Log.v(TAG, "Begin queryDocument: " + documentId);

            boolean isRoot = getConnectionNameFrom(documentId).equals(documentId);
            if (isRoot) {

                MatrixCursor result = new MatrixCursor(resolveDocumentProjection(projection));
                Log.v(TAG, "Is root!");
                final MatrixCursor.RowBuilder row = result.newRow();
                addColumn(result, row, Document.COLUMN_DOCUMENT_ID, documentId);
                addColumn(result, row, Document.COLUMN_DISPLAY_NAME, documentId);
                addColumn(result, row, Document.COLUMN_ICON, R.drawable.ic_launcher);
                addColumn(result, row, Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR);
                addColumn(result, row, Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE);

                result.setNotificationUri(getContext().getContentResolver(), DocumentsContract.buildDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, documentId));
                return result;

            } else {

                MatrixCursor result1 = connectIfNecessary(documentId, projection, false);
                if (result1 != null)
                    return result1;

                {
                    MatrixCursor result = new MatrixCursor(resolveDocumentProjection(projection));

                    String entry;
                    try {
                        entry = sftp_session.stat(getRemotePath(documentId));
                    } catch (FileNotFoundException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        Log.e(TAG, "Unable to query " + documentId, e);
                        throw new FileNotFoundException("Unable to query "
                                + getFilename(documentId) + ": " + e.getMessage());
                    }
                    RemoteDocument document = parseRemoteDocument(
                            entry + " " + getFilename(documentId));
                    if (document == null) {
                        throw new FileNotFoundException("Unable to read metadata for "
                                + getFilename(documentId) + ": " + sftp_session.getLastError());
                    }
                    includeFile(result, documentId, document);

                    result.setNotificationUri(getContext().getContentResolver(), DocumentsContract.buildDocumentUri(BuildConfig.DOCUMENTS_AUTHORITY, documentId));
                    return result;
                }
            }

        }
    }
    // END_INCLUDE(query_document)

    // BEGIN_INCLUDE(query_child_documents)
    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection,
                                      String sortOrder) throws FileNotFoundException {
        QueryOptions options = new QueryOptions();
        if (sortOrder != null && !sortOrder.trim().isEmpty()) {
            String[] parts = sortOrder.trim().split("\\s+");
            if (parts.length <= 2) {
                String column = parts[0].replace("\"", "").replace("`", "");
                boolean validDirection = parts.length == 1
                        || "ASC".equalsIgnoreCase(parts[1])
                        || "DESC".equalsIgnoreCase(parts[1]);
                if (validDirection && isSortableColumn(column)) {
                    options.sortColumns = new String[]{column};
                    options.descending = parts.length == 2 && "DESC".equalsIgnoreCase(parts[1]);
                }
            }
        }
        return queryChildDocumentsInternal(parentDocumentId, projection, options);
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection,
                                      Bundle queryArgs) throws FileNotFoundException {
        QueryOptions options = new QueryOptions();
        if (queryArgs != null) {
            options.sortColumns = supportedSortColumns(
                    queryArgs.getStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS));
            options.descending = queryArgs.getInt(
                    ContentResolver.QUERY_ARG_SORT_DIRECTION,
                    ContentResolver.QUERY_SORT_DIRECTION_ASCENDING)
                    == ContentResolver.QUERY_SORT_DIRECTION_DESCENDING;
            options.offset = Math.max(0,
                    queryArgs.getInt(ContentResolver.QUERY_ARG_OFFSET, 0));
            int requestedLimit = queryArgs.getInt(
                    ContentResolver.QUERY_ARG_LIMIT, Integer.MAX_VALUE);
            if (requestedLimit >= 0) {
                options.limit = requestedLimit;
            }
        }
        return queryChildDocumentsInternal(parentDocumentId, projection, options);
    }

    private Cursor queryChildDocumentsInternal(String parentDocumentId, String[] projection,
                                               QueryOptions options)
            throws FileNotFoundException {
        MatrixCursor connectionCursor = connectIfNecessary(parentDocumentId, projection, true);
        if (connectionCursor != null) {
            return connectionCursor;
        }

        CacheEntry cacheEntry;
        boolean startListing = false;
        synchronized (cache_ls) {
            cacheEntry = cache_ls.get(parentDocumentId);
            if (cacheEntry == null) {
                cacheEntry = new CacheEntry();
                cache_ls.put(parentDocumentId, cacheEntry);
                startListing = true;
            }
        }
        if (startListing) {
            startDirectoryListing(parentDocumentId, cacheEntry);
        }
        synchronized (cacheEntry) {
            return createDirectoryCursor(parentDocumentId, projection, cacheEntry.files,
                    options, cacheEntry.loading, cacheEntry.error);
        }
    }

    private void startDirectoryListing(String parentDocumentId, CacheEntry cacheEntry) {
        new Thread(() -> {
            try {
                sftp_session.ls(getRemotePath(parentDocumentId), new SFTP.onGetFileListener() {
                    @Override
                    public boolean listen(String entry) {
                        if (parseRemoteDocument(entry) == null) {
                            return true;
                        }
                        int entriesRead;
                        synchronized (cacheEntry) {
                            cacheEntry.files.add(entry);
                            entriesRead = cacheEntry.files.size();
                        }
                        if (entriesRead == 1
                                || entriesRead % LISTING_PROGRESS_NOTIFY_INTERVAL == 0) {
                            notifyChildrenChanged(parentDocumentId);
                        }
                        return true;
                    }

                    @Override
                    public void done() {
                        synchronized (cacheEntry) {
                            cacheEntry.loading = false;
                        }
                        notifyChildrenChanged(parentDocumentId);
                    }

                    @Override
                    public void failed(String message) {
                        synchronized (cacheEntry) {
                            cacheEntry.loading = false;
                            cacheEntry.error = message;
                        }
                        notifyChildrenChanged(parentDocumentId);
                    }
                });
            } catch (RuntimeException e) {
                Log.e(TAG, "Unable to list " + parentDocumentId, e);
                synchronized (cacheEntry) {
                    cacheEntry.loading = false;
                    cacheEntry.error = e.getMessage() == null
                            ? "Unable to read remote directory"
                            : e.getMessage();
                }
                notifyChildrenChanged(parentDocumentId);
            }
        }, "SFTP directory listing").start();
    }

    private MatrixCursor createDirectoryCursor(String parentDocumentId, String[] projection,
                                              List<String> entries, QueryOptions options,
                                              boolean loading, String error) {
        List<RemoteDocument> documents = new ArrayList<>();
        for (String entry : entries) {
            RemoteDocument document = parseRemoteDocument(entry);
            if (document != null) {
                documents.add(document);
            }
        }
        if (options.sortColumns.length > 0) {
            documents.sort(remoteDocumentComparator(options));
        }

        int start = Math.min(options.offset, documents.size());
        int end = (int) Math.min((long) documents.size(),
                (long) start + options.limit);
        final int entriesRead = documents.size();
        final String info = loading
                ? (entriesRead == 0
                        ? getContext().getString(R.string.folder_reading)
                        : getContext().getString(R.string.folder_reading_count, entriesRead))
                : null;
        MatrixCursor result = new MatrixCursor(resolveDocumentProjection(projection)) {
            @Override
            public Bundle getExtras() {
                Bundle bundle = new Bundle();
                bundle.putBoolean(DocumentsContract.EXTRA_LOADING, loading);
                if (info != null) {
                    bundle.putString(DocumentsContract.EXTRA_INFO, info);
                }
                if (error != null) {
                    bundle.putString(DocumentsContract.EXTRA_ERROR, error);
                    bundle.putString(DocumentsContract.EXTRA_INFO, error);
                }
                return bundle;
            }
        };
        for (int i = start; i < end; i++) {
            RemoteDocument document = documents.get(i);
            includeFile(result, parentDocumentId + "/" + document.filename, document);
        }
        result.setNotificationUri(getContext().getContentResolver(),
                DocumentsContract.buildChildDocumentsUri(
                        BuildConfig.DOCUMENTS_AUTHORITY, parentDocumentId));
        return result;
    }

    private static boolean isSortableColumn(String column) {
        return Document.COLUMN_DISPLAY_NAME.equals(column)
                || Document.COLUMN_LAST_MODIFIED.equals(column)
                || Document.COLUMN_SIZE.equals(column)
                || Document.COLUMN_MIME_TYPE.equals(column);
    }

    private static String[] supportedSortColumns(String[] columns) {
        if (columns == null || columns.length == 0) {
            return new String[0];
        }
        List<String> supported = new ArrayList<>();
        for (String column : columns) {
            if (column != null && isSortableColumn(column)) {
                supported.add(column);
            }
        }
        return supported.toArray(new String[0]);
    }

    private static Comparator<RemoteDocument> remoteDocumentComparator(QueryOptions options) {
        return (left, right) -> {
            for (String column : options.sortColumns) {
                int comparison;
                if (Document.COLUMN_LAST_MODIFIED.equals(column)) {
                    comparison = Long.compare(left.lastModified, right.lastModified);
                } else if (Document.COLUMN_SIZE.equals(column)) {
                    comparison = Long.compare(left.size, right.size);
                } else if (Document.COLUMN_MIME_TYPE.equals(column)) {
                    comparison = left.mimeType.compareToIgnoreCase(right.mimeType);
                } else {
                    comparison = left.filename.compareToIgnoreCase(right.filename);
                }
                if (comparison != 0) {
                    return options.descending ? -comparison : comparison;
                }
            }
            return left.filename.compareToIgnoreCase(right.filename);
        };
    }
    // END_INCLUDE(query_child_documents)


    // BEGIN_INCLUDE(open_document)
    @Override
    public ParcelFileDescriptor openDocument(final String documentId, final String mode, CancellationSignal signal)
            throws FileNotFoundException {

        if (signal != null) {
            signal.throwIfCanceled();
        }
        ensureConnected(documentId);
        if (signal != null) {
            signal.throwIfCanceled();
        }

        try {
            ParcelFileDescriptor descriptor = sftp_session.GetParcelFileDescriptor(
                    getContext(), mStorageManager, getRemotePath(documentId), mode,
                    new SftpSession.Listener() {
                @Override
                public void close() {
                    if (mode.startsWith("w") || mode.startsWith("rw") ) {
                        String parentDocumentId = getParent(documentId);
                        notifyChange(parentDocumentId);
                    }
                }
            });
            if (signal != null && signal.isCanceled()) {
                descriptor.close();
                signal.throwIfCanceled();
            }
            return descriptor;
        } catch (IOException e) {
            Log.e(TAG, "Unable to open " + documentId, e);
            throw new FileNotFoundException("Unable to open " + getFilename(documentId)
                    + ": " + (e.getMessage() == null ? "I/O error" : e.getMessage()));
        }
    }
    // END_INCLUDE(open_document)

    // BEGIN_INCLUDE(is_child_document)
    //Test if a document is descendant (child, grandchild, etc) from the given parent.
    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        if (documentId == null || parentDocumentId == null) {
            return false;
        }
        if (documentId.equals(parentDocumentId)) {
            return false;
        }
        if (!documentId.startsWith(parentDocumentId)) {
            return false;
        }
        int nextIndex = parentDocumentId.length();
        return documentId.length() > nextIndex
                && (documentId.charAt(nextIndex) == '/'
                || parentDocumentId.endsWith("/"));
    }
    // END_INCLUDE(is_child_document)

    // BEGIN_INCLUDE(create_document)
    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        Log.v(TAG, "createDocument");
        ensureConnected(parentDocumentId);
        validateDisplayName(displayName);

        String documentId = parentDocumentId + "/" + displayName;
        String remotePath = getRemotePath(documentId);
        int result;
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType)) {
                result = sftp_session.mkdir(remotePath);
            } else {
                result = sftp_session.createFile(remotePath);
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Unable to create " + documentId, e);
            throw new FileNotFoundException("Unable to create " + displayName + ": " + e.getMessage());
        }
        if (result < 0) {
            throw new FileNotFoundException("Unable to create " + displayName
                    + ": " + sftp_session.getLastError());
        }

        notifyChange(parentDocumentId);
        return documentId;
    }
    // END_INCLUDE(create_document)

    // BEGIN_INCLUDE(rename_document)
    @Override
    public String renameDocument(String documentId, String displayName)
            throws FileNotFoundException {
        Log.v(TAG, "renameDocument");
        ensureConnected(documentId);
        if (getConnectionNameFrom(documentId).equals(documentId)) {
            throw new FileNotFoundException("Cannot rename a connection root");
        }
        validateDisplayName(displayName);

        String newName = getParent(documentId)+"/"+displayName;
        if (newName.equals(documentId)) {
            return documentId;
        }
        int res = sftp_session.rename(getRemotePath(documentId), getRemotePath(newName));
        if (res <0) {
            throw new FileNotFoundException(sftp_session.getLastError());
        }

        String parentDocumentId = getParent(documentId);
        notifyChange(parentDocumentId);

        return newName;
    }
    // END_INCLUDE(rename_document)


    // BEGIN_INCLUDE(delete_document)
    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        Log.v(TAG, "deleteDocument " + documentId);
        ensureConnected(documentId);
        if (getConnectionNameFrom(documentId).equals(documentId)) {
            throw new FileNotFoundException("Cannot delete a connection root");
        }
        int res = sftp_session.rm(getRemotePath(documentId));
        if (res <0) {
            throw new FileNotFoundException(sftp_session.getLastError());
        }

        String parentDocumentId = getParent(documentId);
        notifyChange(parentDocumentId);
    }
    // END_INCLUDE(delete_document)


    // BEGIN_INCLUDE(remove_document)
    @Override
    public void removeDocument(String documentId, String parentDocumentId)
            throws FileNotFoundException {
        Log.v(TAG, "removeDocument " + documentId + " " + parentDocumentId);
        if (!getParent(documentId).equals(parentDocumentId)) {
            throw new FileNotFoundException("Document is not a child of the specified parent");
        }
        deleteDocument(documentId);
    }
    // END_INCLUDE(remove_document)


    // BEGIN_INCLUDE(copyDocument)
    @Override
    public String copyDocument(String sourceDocumentId, String targetParentDocumentId)
            throws FileNotFoundException {
        Log.v(TAG, "copyDocument");
        ensureConnected(sourceDocumentId);
        validateDocumentId(targetParentDocumentId);
        if (getConnectionNameFrom(sourceDocumentId)
                .equals(getConnectionNameFrom(targetParentDocumentId)) == false) {
            throw new FileNotFoundException("Copying between connections is not supported");
        }
        if (getConnectionNameFrom(sourceDocumentId).equals(sourceDocumentId)) {
            throw new FileNotFoundException("Cannot copy a connection root");
        }
        if (isChildDocument(sourceDocumentId, targetParentDocumentId)) {
            throw new FileNotFoundException("Cannot copy a directory into itself");
        }

        int i = sourceDocumentId.lastIndexOf("/");
        if (i>0) {
            String newDocumentID = targetParentDocumentId + sourceDocumentId.substring(i);
            String targetPath = getRemotePath(targetParentDocumentId)
                    + "/" + sourceDocumentId.substring(i + 1);
            int res = sftp_session.cp(getRemotePath(sourceDocumentId), targetPath);
            if (res <0) {
                throw new FileNotFoundException(sftp_session.getLastError());
            }

            notifyChange(targetParentDocumentId);

            return newDocumentID;
        }

        throw new FileNotFoundException("Failed to copy document " + sourceDocumentId);

    }
    // END_INCLUDE(copyDocument)


    // BEGIN_INCLUDE(moveDocument)
    @Override
    public String moveDocument(String sourceDocumentId, String sourceParentDocumentId,
                               String targetParentDocumentId) throws FileNotFoundException {
        Log.v(TAG, "moveDocument");
        ensureConnected(sourceDocumentId);
        validateDocumentId(sourceParentDocumentId);
        validateDocumentId(targetParentDocumentId);
        if (!getParent(sourceDocumentId).equals(sourceParentDocumentId)) {
            throw new FileNotFoundException("Document is not a child of the specified source parent");
        }
        if (!getConnectionNameFrom(sourceDocumentId)
                .equals(getConnectionNameFrom(targetParentDocumentId))) {
            throw new FileNotFoundException("Moving between connections is not supported");
        }
        if (getConnectionNameFrom(sourceDocumentId).equals(sourceDocumentId)) {
            throw new FileNotFoundException("Cannot move a connection root");
        }
        if (sourceDocumentId.equals(targetParentDocumentId)
                || isChildDocument(sourceDocumentId, targetParentDocumentId)) {
            throw new FileNotFoundException("Cannot move a directory into itself");
        }

        String targetDocumentId = targetParentDocumentId +  sourceDocumentId.substring(sourceParentDocumentId.length());

        int res = sftp_session.rename(getRemotePath(sourceDocumentId), getRemotePath(targetDocumentId) );
        if (res<0) {
            Log.e(TAG, "Error renaming" + String.format("%s -> %s\n", sourceDocumentId, targetDocumentId));
            throw new FileNotFoundException("Failed to move document " + sourceDocumentId);
        }

        // sync database
        notifyChange(sourceParentDocumentId);
        notifyChange(targetParentDocumentId);

        return targetDocumentId;
    }
    // END_INCLUDE(moveDocument)

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        validateDocumentId(documentId);
        if (getConnectionNameFrom(documentId).equals(documentId)) {
            return Document.MIME_TYPE_DIR;
        }
        ensureConnected(documentId);
        String filename = getFilename(documentId);
        RemoteDocument document = parseRemoteDocument(
                sftp_session.stat(getRemotePath(documentId)) + " " + filename);
        if (document == null) {
            throw new FileNotFoundException("Unable to read metadata for " + filename);
        }
        return document.mimeType;
    }

    /**
     * @param projection the requested root column projection
     * @return either the requested root column projection, or the default projection if the
     * requested projection is null.
     */
    private static String[] resolveRootProjection(String[] projection) {
        return projection != null ? projection : DEFAULT_ROOT_PROJECTION;
    }

    private static String[] resolveDocumentProjection(String[] projection) {
        return projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION;
    }

    /**
     * Get the MIME data type of a document, given its filename.
     *
     * @param name the filename of the document
     * @return the MIME data type of a document
     */
    private static String getTypeForName(String name) {
        final int lastDot = name.lastIndexOf('.');
        if (lastDot >= 0) {
            final String extension = name.substring(lastDot + 1);
            final String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
            if (mime != null) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    /**
     * Add a representation of a file to a cursor.
     *
     * @param result the cursor to modify
     * @param parentId  the document ID representing the desired file (may be null if given file)
     * @param entry   the string with all the data of the docId)
     */
    private RemoteDocument parseRemoteDocument(String entry) {
        if (entry == null) {
            return null;
        }
        String[] fields = entry.trim().split("\\s+", 4);
        if (fields.length < 4) {
            Log.w(TAG, "Ignoring malformed SFTP listing entry: " + entry);
            return null;
        }
        String permissions = fields[0];
        String filename = fields[3];
        if (filename.isEmpty() || ".".equals(filename) || "..".equals(filename)
                || filename.indexOf('/') >= 0) {
            return null;
        }

        final long dateTime;
        final long filesize;
        try {
            dateTime = Long.parseLong(fields[1]);
            filesize = Long.parseLong(fields[2]);
            if (filesize < 0 || dateTime > Long.MAX_VALUE / 1000
                    || dateTime < Long.MIN_VALUE / 1000) {
                throw new NumberFormatException("Metadata value out of range");
            }
        } catch (NumberFormatException e) {
            Log.w(TAG, "Ignoring SFTP entry with invalid metadata: " + entry, e);
            return null;
        }

        int flags = 0;
        String mimeType = "application/octet-stream";
        if (permissions.startsWith("d")) {
            mimeType = Document.MIME_TYPE_DIR;
            flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        } else {
            flags |= Document.FLAG_SUPPORTS_WRITE;
            flags |= Document.FLAG_SUPPORTS_DELETE;

            flags |= Document.FLAG_SUPPORTS_RENAME;
            if (SDK_INT >= Build.VERSION_CODES.N) {
                flags |= Document.FLAG_SUPPORTS_REMOVE;
                flags |= Document.FLAG_SUPPORTS_MOVE;
                flags |= Document.FLAG_SUPPORTS_COPY;
            }
            mimeType = getTypeForName(filename);
        }
        return new RemoteDocument(filename, mimeType, filesize, dateTime * 1000, flags);
    }

    private void includeFile(MatrixCursor result, String documentId, RemoteDocument document) {
        MatrixCursor.RowBuilder row = result.newRow();
        addColumn(result, row, Document.COLUMN_DOCUMENT_ID, documentId);
        addColumn(result, row, Document.COLUMN_DISPLAY_NAME, document.filename);
        addColumn(result, row, Document.COLUMN_SIZE, document.size);
        addColumn(result, row, Document.COLUMN_MIME_TYPE, document.mimeType);
        addColumn(result, row, Document.COLUMN_LAST_MODIFIED, document.lastModified);
        addColumn(result, row, Document.COLUMN_FLAGS, document.flags);
        addColumn(result, row, Document.COLUMN_ICON, R.drawable.ic_launcher);
    }

     /**
     * Placeholder function to determine whether the user is logged in.
     */
    private boolean isUserLoggedIn() {
        final SharedPreferences sharedPreferences =
                getContext().getSharedPreferences(getContext().getString(R.string.app_name),
                        Context.MODE_PRIVATE);
        return sharedPreferences.getBoolean(getContext().getString(R.string.key_logged_in), false);
    }
}
