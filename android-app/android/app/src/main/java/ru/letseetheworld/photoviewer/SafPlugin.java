package ru.letseetheworld.photoviewer;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Base64;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import androidx.activity.result.ActivityResult;
import androidx.core.content.ContextCompat;
import com.getcapacitor.PermissionState;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Папки через Storage Access Framework: системный выбор папки (ACTION_OPEN_DOCUMENT_TREE) с постоянным
 * разрешением на чтение и список содержимого. Сами файлы страница читает по адресам
 * https://localhost/_saf_/file?u=<uri> (см. AppWebViewClient).
 */
@CapacitorPlugin(
    name = "Saf",
    permissions = {
        @Permission(alias = "mediaLocation", strings = { Manifest.permission.ACCESS_MEDIA_LOCATION }),
        @Permission(alias = "media", strings = { Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO }),
        @Permission(alias = "storage", strings = { Manifest.permission.READ_EXTERNAL_STORAGE })
    }
)
public class SafPlugin extends Plugin {

    /** Есть ли доступ к геометкам в EXIF (до Android 10 он есть всегда) */
    static boolean hasMediaLocation(android.content.Context ctx) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
            || ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private JSObject locState() {
        JSObject r = new JSObject();
        r.put("granted", hasMediaLocation(getContext()));
        r.put("sdk", Build.VERSION.SDK_INT);
        return r;
    }

    /** { granted, sdk } — без запроса */
    @PluginMethod
    public void mediaLocationState(PluginCall call) { call.resolve(locState()); }

    /** Запросить доступ к фото/видео и к геометкам в них; ответ — { granted, sdk } */
    @PluginMethod
    public void requestMediaLocation(PluginCall call) {
        if (hasMediaLocation(getContext())) { call.resolve(locState()); return; }
        String[] aliases = Build.VERSION.SDK_INT >= 33
            ? new String[] { "media", "mediaLocation" }
            : new String[] { "storage", "mediaLocation" };
        requestPermissionForAliases(aliases, call, "mediaLocationResult");
    }

    @PermissionCallback
    private void mediaLocationResult(PluginCall call) { call.resolve(locState()); }

    @PluginMethod
    public void pickFolder(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            startActivityForResult(call, i, "pickResult");
        } catch (ActivityNotFoundException e) {
            call.reject("На этом устройстве нет системного окна выбора папок", "NO_PICKER");
        }
    }

    @ActivityCallback
    private void pickResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("Выбор папки отменён", "CANCELLED");
            return;
        }
        Uri tree = result.getData().getData();
        try {
            getContext().getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // некоторые оболочки не дают постоянное разрешение — тогда доступ будет до перезапуска
        }
        JSObject r = new JSObject();
        r.put("uri", tree.toString());
        r.put("name", displayName(tree, DocumentsContract.getTreeDocumentId(tree)));
        call.resolve(r);
    }

    /** Содержимое папки: { items: [{ id, name, mime, size, mtime, dir, uri }] } */
    @PluginMethod
    public void list(PluginCall call) {
        String treeStr = call.getString("uri");
        if (treeStr == null) { call.reject("нет uri"); return; }
        Uri tree = Uri.parse(treeStr);
        String docId = call.getString("docId");
        if (docId == null) docId = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        };
        JSArray items = new JSArray();
        try (Cursor c = getContext().getContentResolver().query(children, cols, null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    String id = c.getString(0), mime = c.getString(2);
                    JSObject o = new JSObject();
                    o.put("id", id);
                    o.put("name", c.getString(1));
                    o.put("mime", mime);
                    o.put("size", c.isNull(3) ? 0 : c.getLong(3));
                    o.put("mtime", c.isNull(4) ? 0 : c.getLong(4));
                    o.put("dir", DocumentsContract.Document.MIME_TYPE_DIR.equals(mime));
                    o.put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, id).toString());
                    items.put(o);
                }
            }
        } catch (SecurityException e) {
            call.reject("Нет доступа к папке — выберите её заново", "NO_ACCESS");
            return;
        } catch (Exception e) {
            call.reject("Не удалось прочитать папку: " + e.getMessage(), "LIST_FAILED");
            return;
        }
        JSObject r = new JSObject();
        r.put("items", items);
        call.resolve(r);
    }

    /** Есть ли ещё постоянное разрешение на папку: { ok } */
    @PluginMethod
    public void check(PluginCall call) {
        String uri = call.getString("uri");
        boolean ok = false;
        for (UriPermission p : getContext().getContentResolver().getPersistedUriPermissions()) {
            if (p.isReadPermission() && p.getUri().toString().equals(uri)) { ok = true; break; }
        }
        JSObject r = new JSObject();
        r.put("ok", ok);
        call.resolve(r);
    }

    private String displayName(Uri tree, String docId) {
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        ContentResolver cr = getContext().getContentResolver();
        try (Cursor c = cr.query(doc, new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        int i = docId.lastIndexOf(':');
        return i >= 0 ? docId.substring(i + 1) : docId;
    }

    // ---------- экспорт: CSV через «Сохранить как», копирование избранного в выбранную папку ----------

    /** Системное окно «Сохранить как»: { name, mime, text } → { saved, name } */
    @PluginMethod
    public void saveFile(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(call.getString("mime", "text/plain"));
        i.putExtra(Intent.EXTRA_TITLE, call.getString("name", "export.txt"));
        try {
            startActivityForResult(call, i, "saveResult");
        } catch (ActivityNotFoundException e) {
            call.reject("На этом устройстве нет системного окна сохранения файлов", "NO_PICKER");
        }
    }

    @ActivityCallback
    private void saveResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("Сохранение отменено", "CANCELLED");
            return;
        }
        Uri u = result.getData().getData();
        try (OutputStream os = getContext().getContentResolver().openOutputStream(u, "wt")) {
            if (os == null) throw new java.io.IOException("нет доступа к файлу");
            os.write(call.getString("text", "").getBytes(StandardCharsets.UTF_8));
            JSObject r = new JSObject();
            r.put("saved", true);
            r.put("name", displayNameOf(u));
            call.resolve(r);
        } catch (Exception e) {
            call.reject("Не удалось записать файл: " + e.getMessage());
        }
    }

    /** Папка для записи (копирование избранного): { uri, name } */
    @PluginMethod
    public void pickTarget(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            startActivityForResult(call, i, "targetResult");
        } catch (ActivityNotFoundException e) {
            call.reject("На этом устройстве нет системного окна выбора папок", "NO_PICKER");
        }
    }

    @ActivityCallback
    private void targetResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("Выбор папки отменён", "CANCELLED");
            return;
        }
        Uri tree = result.getData().getData();
        try {
            getContext().getContentResolver().takePersistableUriPermission(tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException ignored) { }
        JSObject r = new JSObject();
        r.put("uri", tree.toString());
        r.put("name", displayName(tree, DocumentsContract.getTreeDocumentId(tree)));
        call.resolve(r);
    }

    private Uri createIn(String target, String mime, String name) throws Exception {
        Uri tree = Uri.parse(target);
        Uri dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        Uri out = DocumentsContract.createDocument(getContext().getContentResolver(), dir, mime, name);   // при совпадении имени система добавит (1)
        if (out == null) throw new java.io.IOException("не удалось создать файл");
        return out;
    }

    /** Исходный файл — с геометками, если есть доступ к местоположению в медиа (иначе обычный) */
    private InputStream openSource(Uri src) throws Exception {
        ContentResolver cr = getContext().getContentResolver();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasMediaLocation(getContext())) {
            try {
                Uri m = MediaStore.getMediaUri(getContext(), src);
                if (m != null) {
                    InputStream in = cr.openInputStream(MediaStore.setRequireOriginal(m));
                    if (in != null) return in;
                }
            } catch (Exception ignored) { }
        }
        return cr.openInputStream(src);
    }

    /** Копировать документ: { target (папка из pickTarget), src (uri файла), name } */
    @PluginMethod
    public void copyFile(PluginCall call) {
        try {
            Uri src = Uri.parse(call.getString("src"));
            String mime = getContext().getContentResolver().getType(src);
            if (mime == null) mime = "application/octet-stream";
            Uri out = createIn(call.getString("target"), mime, call.getString("name", "file"));
            try (InputStream in = openSource(src); OutputStream os = getContext().getContentResolver().openOutputStream(out)) {
                if (in == null || os == null) throw new java.io.IOException("нет доступа");
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            call.resolve();
        } catch (Exception e) {
            call.reject("Не удалось скопировать: " + e.getMessage());
        }
    }

    /** Записать файл из base64 (например, с Яндекс.Диска): { target, name, mime, base64 } */
    @PluginMethod
    public void writeFile(PluginCall call) {
        try {
            Uri out = createIn(call.getString("target"), call.getString("mime", "application/octet-stream"), call.getString("name", "file"));
            try (OutputStream os = getContext().getContentResolver().openOutputStream(out)) {
                if (os == null) throw new java.io.IOException("нет доступа");
                os.write(Base64.decode(call.getString("base64", ""), Base64.DEFAULT));
            }
            call.resolve();
        } catch (Exception e) {
            call.reject("Не удалось записать: " + e.getMessage());
        }
    }

    private String displayNameOf(Uri u) {
        try (Cursor c = getContext().getContentResolver().query(u, new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return null;
    }
}
