package net.brawlonline.emissary;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.util.Log;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * The app's game files (GameActivity.dataDir: the games' SD cards, the User folder, the disc) in the phone's Files
 * app, as Dolphin's DocumentProvider shows its User folder: since Android 11 a file manager can't open an app's own
 * folders, so this is how a player looks at what the games take and deletes an old card by hand (the launcher's
 * Settings > Game "Open Card Folder", and the games' "Open game folder": shell.openPath, {@link #open}).
 */
public final class AppFilesProvider extends DocumentsProvider {
    static final String ROOT_ID = "root";

    private static final String[] ROOT_COLUMNS = {
            Root.COLUMN_ROOT_ID, Root.COLUMN_TITLE, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_DOCUMENT_ID,
    };
    private static final String[] DOCUMENT_COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE, Document.COLUMN_FLAGS,
    };

    static String authority(Context c) { return c.getPackageName() + ".files"; }

    private File root() { return GameActivity.dataDir(getContext()); }

    @Override
    public boolean onCreate() { return true; }

    @Override
    public Cursor queryRoots(String[] projection) {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : ROOT_COLUMNS);
        result.newRow()
                .add(Root.COLUMN_ROOT_ID, ROOT_ID)
                .add(Root.COLUMN_TITLE, getContext().getString(R.string.app_name))
                .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_DOCUMENT_ID, ROOT_ID);
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        add(result, file(documentId));
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        final MatrixCursor result = new MatrixCursor(projection != null ? projection : DOCUMENT_COLUMNS);
        final File[] files = file(parentDocumentId).listFiles();
        if (files != null) for (File f : files) add(result, f);
        result.setNotificationUri(getContext().getContentResolver(),
                DocumentsContract.buildChildDocumentsUri(authority(getContext()), parentDocumentId));
        return result;
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode));
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        final File f = file(documentId);
        if (f.equals(root())) throw new FileNotFoundException("the app's folder itself");
        Online.deleteRecursively(f);
        if (f.exists()) throw new FileNotFoundException("could not delete " + f);
        final String parent = documentId.substring(0, documentId.lastIndexOf('/'));
        getContext().getContentResolver().notifyChange(
                DocumentsContract.buildChildDocumentsUri(authority(getContext()), parent), null);
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        return documentId.startsWith(parentDocumentId + "/");
    }

    private void add(MatrixCursor result, File f) {
        int flags = 0;
        final String mime;
        if (f.isDirectory()) {
            mime = Document.MIME_TYPE_DIR;
        } else {
            final String ext = MimeTypeMap.getFileExtensionFromUrl(f.getName());
            final String known = ext.isEmpty() ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            mime = known != null ? known : "application/octet-stream";
        }
        if (!f.equals(root())) flags |= Document.FLAG_SUPPORTS_DELETE;
        result.newRow()
                .add(Document.COLUMN_DOCUMENT_ID, documentId(f))
                .add(Document.COLUMN_DISPLAY_NAME, f.equals(root()) ? getContext().getString(R.string.app_name) : f.getName())
                .add(Document.COLUMN_MIME_TYPE, mime)
                .add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
                .add(Document.COLUMN_SIZE, f.isFile() ? f.length() : null)
                .add(Document.COLUMN_FLAGS, flags);
    }

    private String documentId(File f) {
        final String rel = root().toURI().relativize(f.toURI()).getPath();
        final String trimmed = rel.endsWith("/") ? rel.substring(0, rel.length() - 1) : rel;
        return trimmed.isEmpty() ? ROOT_ID : ROOT_ID + "/" + trimmed;
    }

    /** The file a document id names; never one outside the app's folder. */
    private File file(String documentId) throws FileNotFoundException {
        if (!documentId.equals(ROOT_ID) && !documentId.startsWith(ROOT_ID + "/")) {
            throw new FileNotFoundException(documentId);
        }
        try {
            final File root = root().getCanonicalFile();
            final File f = (documentId.equals(ROOT_ID) ? root
                    : new File(root, documentId.substring(ROOT_ID.length() + 1))).getCanonicalFile();
            if (!f.equals(root) && !f.getPath().startsWith(root.getPath() + File.separator)) {
                throw new FileNotFoundException(documentId);
            }
            if (!f.exists()) throw new FileNotFoundException(documentId);
            return f;
        } catch (IOException e) {
            throw new FileNotFoundException(documentId + ": " + e.getMessage());
        }
    }

    /**
     * Shows `path` (a folder in the app's files) in the Files app; true when one opened. The Files app opens a
     * provider's root by an intent, not a folder inside it, so the player starts at the app's folder.
     */
    static boolean open(Context c, String path) {
        Log.i(LauncherActivity.TAG, "opening the app's files for " + path);
        final Uri root = DocumentsContract.buildRootUri(authority(c), ROOT_ID);
        for (String action : new String[] {Intent.ACTION_VIEW, "android.provider.action.BROWSE"}) {
            final Intent intent = new Intent(action).addCategory(Intent.CATEGORY_DEFAULT).setData(root)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                c.startActivity(intent);
                return true;
            } catch (Exception e) {
                Log.w(LauncherActivity.TAG, action + " on the app's files", e);
            }
        }
        return false;
    }
}
