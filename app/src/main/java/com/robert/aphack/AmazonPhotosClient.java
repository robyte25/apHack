package com.robert.aphack;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import com.robert.aphack.models.FolderNode;
import com.robert.aphack.models.UsageStat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class AmazonPhotosClient {

    public interface LogListener {
        void onLog(String line);
    }

    public static class AlbumEntry {
        public final String id;
        public final String name;
        public final String displayFileName;
        public final String createdDate;
        public final int chunkCount;
        public final long totalBytes;

        public AlbumEntry(
                String id,
                String name,
                String displayFileName,
                String createdDate,
                int chunkCount,
                long totalBytes
        ) {
            this.id = id;
            this.name = name;
            this.displayFileName = displayFileName;
            this.createdDate = createdDate;
            this.chunkCount = chunkCount;
            this.totalBytes = totalBytes;
        }
    }

    private static final String TAG = "apHack";
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final MediaType OCTET_MEDIA = MediaType.get("application/octet-stream");

    private final Map<String, String> cookies;
    private final String tld;
    private final String driveUrl;
    private final String cdproxyUrl;
    private final String thumbUrl;
    private final OkHttpClient httpClient;
    private final ExecutorService executor;
    private final Random random = new Random();
    private final LogListener logListener;
    private final AtomicInteger folderRequestCounter = new AtomicInteger(0);

    private JSONObject rootNode;
    private List<JSONObject> folders = new ArrayList<>();
    private FolderNode folderTree;

    public AmazonPhotosClient(Map<String, String> cookies, String cdproxyOverride) {
        this(cookies, cdproxyOverride, null);
    }

    public AmazonPhotosClient(Map<String, String> cookies, String cdproxyOverride, LogListener logListener) {
        this.cookies = cookies;
        this.logListener = logListener;
        this.tld = determineTld(cookies);
        this.driveUrl = "https://www.amazon." + this.tld + "/drive/v1";
        this.cdproxyUrl = determineCdproxy(cdproxyOverride);
        this.thumbUrl = "https://thumbnails-photos.amazon." + this.tld + "/v1/thumbnail";

        int threads = Math.max(4, Runtime.getRuntime().availableProcessors());
        this.executor = Executors.newFixedThreadPool(threads);

        String userAgent = Constants.USER_AGENTS.get(random.nextInt(Constants.USER_AGENTS.size()));
        String sessionId = cookies.getOrDefault("session-id", "");

        this.httpClient = new OkHttpClient.Builder()
                .followRedirects(true)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .cookieJar(new CookieJar() {
                    @Override
                    public void saveFromResponse(HttpUrl url, List<Cookie> responseCookies) {
                        for (Cookie c : responseCookies) {
                            cookies.put(c.name(), c.value());
                        }
                    }

                    @Override
                    public List<Cookie> loadForRequest(HttpUrl url) {
                        List<Cookie> list = new ArrayList<>();
                        for (Map.Entry<String, String> e : cookies.entrySet()) {
                            list.add(new Cookie.Builder()
                                    .domain(url.host())
                                    .path("/")
                                    .name(e.getKey())
                                    .value(e.getValue())
                                    .build());
                        }
                        return list;
                    }
                })
                .addInterceptor(chain -> {
                    Request original = chain.request();
                    Request req = original.newBuilder()
                            .header("user-agent", userAgent)
                            .header("x-amzn-sessionid", sessionId)
                            .build();
                    long startNs = System.nanoTime();
                    emitLog("-> " + req.method() + " " + req.url());
                    try {
                        Response resp = chain.proceed(req);
                        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                        emitLog("<- " + resp.code() + " (" + elapsedMs + " ms) " + req.url());
                        return resp;
                    } catch (IOException e) {
                        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                        emitLog("xx NETZWERKFEHLER (" + elapsedMs + " ms) " + req.url() + " :: " + e.getMessage());
                        throw e;
                    }
                })
                .build();
    }

    private void emitLog(String line) {
        Log.d(TAG, line);
        if (logListener != null) {
            logListener.onLog(line);
        }
    }

    private String previewBody(String body) {
        if (body == null) return "";
        String compact = body.replace('\n', ' ').replace('\r', ' ');
        return compact.length() > 400 ? compact.substring(0, 400) + "..." : compact;
    }

    public String determineTld(Map<String, String> cookies) {
        for (String key : cookies.keySet()) {
            if (key.endsWith("_main")) {
                return "com";
            }
            if (key.startsWith("at-acb")) {
                return key.substring("at-acb".length());
            }
        }
        return "de";
    }

    public String determineCdproxy(String override) {
        if (override != null && !override.isBlank()) {
            return override;
        }
        if (Constants.NORTH_AMERICA_TLDS.contains(tld)) {
            return "https://content-na.drive.amazonaws.com/cdproxy/nodes";
        }
        return "https://content-eu.drive.amazonaws.com/cdproxy/nodes";
    }

    public String getThumbnailUrl(String nodeId, int width) {
        String ownerId = rootNode != null ? rootNode.optString("ownerId", "") : "";
        return thumbUrl + "/" + nodeId + "?ownerId=" + ownerId + "&viewBox=" + width;
    }

    public String getRootId() {
        return rootNode != null ? rootNode.optString("id", "") : "";
    }

    public void initialize() throws IOException, JSONException {
        emitLog("[INIT 1/2] TLD=" + tld + ", driveUrl=" + driveUrl + ", cookies=" + cookies.keySet());
        emitLog("[INIT 2/2] Lade Root-Node...");
        this.rootNode = getRoot();
        this.folders = new ArrayList<>();
        this.folderTree = null;
        emitLog("[INIT 2/2 OK] rootId=" + rootNode.optString("id") + ", ownerId=" + rootNode.optString("ownerId"));
    }

    public FolderNode getFolderTree() {
        return folderTree;
    }

    private HttpUrl.Builder baseDriveBuilder(String path) {
        return HttpUrl.parse(driveUrl + path).newBuilder()
                .addQueryParameter("asset", "ALL")
                .addQueryParameter("tempLink", "false")
                .addQueryParameter("resourceVersion", "V2")
                .addQueryParameter("ContentType", "JSON");
    }

    private String executeWithBackoff(Callable<Request> requestFactory, int maxRetries, double base, double maxWait)
            throws IOException {
        IOException lastError = null;
        for (int i = 0; i <= maxRetries; i++) {
            try {
                Request req = requestFactory.call();
                try (Response resp = httpClient.newCall(req).execute()) {
                    int code = resp.code();
                    String body = resp.body() != null ? resp.body().string() : "";
                    emitLog("   BODY [" + code + "]: " + previewBody(body));
                    if (code == 409) {
                        return body;
                    }
                    if (code == 401) {
                        throw new IOException("401 Unauthorized: Cookies abgelaufen.");
                    }
                    if (resp.isSuccessful()) {
                        return body;
                    }
                    lastError = new IOException("HTTP " + code + ": " + body);
                }
            } catch (IOException e) {
                if (e.getMessage() != null && e.getMessage().contains("401")) {
                    throw e;
                }
                lastError = e;
            } catch (Exception e) {
                lastError = new IOException(e);
            }

            if (i < maxRetries) {
                double sleepSec = Math.min(random.nextDouble() * Math.pow(base, i), maxWait);
                emitLog("   RETRY " + (i + 1) + "/" + maxRetries + " in " + String.format("%.2f", sleepSec) + "s (" + lastError.getMessage() + ")");
                try {
                    Thread.sleep((long) (sleepSec * 1000));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during backoff", ie);
                }
            }
        }
        throw lastError != null ? lastError : new IOException("Max retries exceeded");
    }

    public JSONObject getRoot() throws IOException, JSONException {
        HttpUrl url = baseDriveBuilder("/nodes")
                .addQueryParameter("filters", "isRoot:true")
                .build();
        String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 12, 2.0, 20.0);
        JSONArray data = new JSONObject(raw).getJSONArray("data");
        return data.getJSONObject(0);
    }

    public List<JSONObject> getFolders() throws IOException, JSONException {
        List<JSONObject> result = Collections.synchronizedList(new ArrayList<>());
        String rootId = rootNode.optString("id");
        folderRequestCounter.set(0);
        fetchFoldersRecursive(rootId, result);
        this.folders = new ArrayList<>(result);
        this.folderTree = TreeHelper.buildTree(this.folders, rootId);
        return result;
    }

    private void fetchFoldersRecursive(String parentId, List<JSONObject> out) throws IOException, JSONException {
        int reqNum = folderRequestCounter.incrementAndGet();
        emitLog("   [FOLDER #" + reqNum + "] parentId=" + parentId);
        HttpUrl url = baseDriveBuilder("/nodes/" + parentId + "/children")
                .addQueryParameter("filters", "kind:FOLDER")
                .build();
        String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 6, 2.0, 10.0);
        JSONArray data = new JSONObject(raw).optJSONArray("data");
        if (data == null || data.length() == 0) return;

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject folder = data.getJSONObject(i);
            out.add(folder);
            String folderId = folder.optString("id");
            futures.add(executor.submit(() -> {
                fetchFoldersRecursive(folderId, out);
                return null;
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                throw new IOException("Folder traversal failed", e);
            }
        }
    }

    public List<UsageStat> getUsage() throws IOException, JSONException {
        emitLog("[USAGE] Lade Speicherstatistik...");
        HttpUrl url = baseDriveBuilder("/account/usage").build();
        String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 12, 2.0, 20.0);
        JSONObject obj = new JSONObject(raw);
        obj.remove("lastCalculated");

        List<UsageStat> stats = new ArrayList<>();
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject entry = obj.optJSONObject(key);
            if (entry == null) continue;
            JSONObject billable = entry.optJSONObject("billable");
            JSONObject total = entry.optJSONObject("total");
            stats.add(new UsageStat(
                    key,
                    billable != null ? billable.optLong("bytes", 0L) : 0L,
                    billable != null ? billable.optLong("count", 0L) : 0L,
                    total != null ? total.optLong("bytes", 0L) : 0L,
                    total != null ? total.optLong("count", 0L) : 0L
            ));
        }
        return stats;
    }

    public JSONObject getTopPhoto() throws IOException, JSONException {
        HttpUrl url = baseDriveBuilder("/search")
                .addQueryParameter("limit", "1")
                .addQueryParameter("offset", "0")
                .addQueryParameter("filters", "type:(PHOTOS)")
                .addQueryParameter("lowResThumbnail", "true")
                .addQueryParameter("searchContext", "customer")
                .addQueryParameter("sort", "['createdDate DESC']")
                .build();

        JSONObject response = new JSONObject(executeWithBackoff(
                () -> new Request.Builder().url(url).get().build(), 12, 2.0, 20.0));
        JSONArray arr = response.optJSONArray("data");
        if (arr == null || arr.length() == 0) {
            return null;
        }
        return arr.optJSONObject(0);
    }

    public List<JSONObject> query(String filters, int offset, int maxLimit) throws IOException, JSONException {
        HttpUrl firstUrl = baseDriveBuilder("/search")
                .addQueryParameter("limit", String.valueOf(Constants.MAX_LIMIT))
                .addQueryParameter("offset", String.valueOf(offset))
                .addQueryParameter("filters", filters)
                .addQueryParameter("lowResThumbnail", "true")
                .addQueryParameter("searchContext", "customer")
                .addQueryParameter("sort", "['createdDate DESC']")
                .build();

        JSONObject initial = new JSONObject(executeWithBackoff(
                () -> new Request.Builder().url(firstUrl).get().build(), 12, 2.0, 20.0));

        List<JSONObject> allNodes = new ArrayList<>();
        appendData(initial, allNodes);

        int count = initial.optInt("count", 0);
        if (count <= Constants.MAX_LIMIT) {
            return allNodes;
        }

        int targetMax = Math.min(count, maxLimit);
        List<Future<List<JSONObject>>> futures = new ArrayList<>();
        for (int o = offset + Constants.MAX_LIMIT; o < targetMax; o += Constants.MAX_LIMIT) {
            final int currentOffset = o;
            futures.add(executor.submit(() -> {
                HttpUrl pageUrl = baseDriveBuilder("/search")
                        .addQueryParameter("limit", String.valueOf(Constants.MAX_LIMIT))
                        .addQueryParameter("offset", String.valueOf(currentOffset))
                        .addQueryParameter("filters", filters)
                        .addQueryParameter("lowResThumbnail", "true")
                        .addQueryParameter("searchContext", "customer")
                        .addQueryParameter("sort", "['createdDate DESC']")
                        .build();
                JSONObject page = new JSONObject(executeWithBackoff(
                        () -> new Request.Builder().url(pageUrl).get().build(), 12, 2.0, 20.0));
                List<JSONObject> items = new ArrayList<>();
                appendData(page, items);
                return items;
            }));
        }

        for (Future<List<JSONObject>> f : futures) {
            try {
                allNodes.addAll(f.get());
            } catch (Exception e) {
                throw new IOException("Search pagination failed", e);
            }
        }
        return allNodes;
    }

    public List<JSONObject> photos() throws IOException, JSONException {
        return query("type:(PHOTOS)", 0, Integer.MAX_VALUE);
    }

    public List<JSONObject> videos() throws IOException, JSONException {
        return query("type:(VIDEOS)", 0, Integer.MAX_VALUE);
    }

    public List<AlbumEntry> findApHackAlbums() throws IOException, JSONException {
        HttpUrl url = baseDriveBuilder("/nodes")
                .addQueryParameter("filters", "kind:VISUAL_COLLECTION AND status:AVAILABLE")
                .addQueryParameter("limit", "200")
                .build();
        String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 12, 2.0, 20.0);
        JSONArray data = new JSONObject(raw).optJSONArray("data");
        List<AlbumEntry> result = new ArrayList<>();
        if (data == null) return result;

        for (int i = 0; i < data.length(); i++) {
            JSONObject node = data.optJSONObject(i);
            if (node == null) continue;
            String name = node.optString("name", "");
            if (name.startsWith("apHack,") && !name.startsWith("apHack_DELETED_")) {
                String id = node.optString("id", "");
                String createdDate = node.optString("createdDate", "");
                String tag = name.substring("apHack,".length());
                int lastUnderscore = tag.lastIndexOf('_');
                String pretty = (lastUnderscore > 0)
                        ? tag.substring(0, lastUnderscore) + "." + tag.substring(lastUnderscore + 1)
                        : tag;

                int chunkCount = 0;
                long totalBytes = 0L;
                try {
                    JSONArray children = listAlbumChildNodes(id);
                    chunkCount = children.length();
                    for (int c = 0; c < children.length(); c++) {
                        JSONObject child = children.optJSONObject(c);
                        if (child != null) {
                            JSONObject contentProperties = child.optJSONObject("contentProperties");
                            if (contentProperties != null) {
                                totalBytes += contentProperties.optLong("size", 0L);
                            }
                        }
                    }
                } catch (Exception ignored) {
                }

                result.add(new AlbumEntry(id, name, pretty, createdDate, chunkCount, totalBytes));
            }
        }
        return result;
    }

    private JSONArray listAlbumChildNodes(String albumId) throws IOException, JSONException {
        HttpUrl url = baseDriveBuilder("/nodes/" + albumId + "/children")
                .addQueryParameter("limit", "200")
                .build();
        String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 12, 2.0, 20.0);
        JSONArray data = new JSONObject(raw).optJSONArray("data");
        return data != null ? data : new JSONArray();
    }

    public List<String> listAlbumChildIds(String albumId) throws IOException, JSONException {
        JSONArray data = listAlbumChildNodes(albumId);
        List<JSONObject> nodes = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject n = data.optJSONObject(i);
            if (n != null) nodes.add(n);
        }
        nodes.sort((a, b) -> Integer.compare(
                extractChunkOrderFromName(a.optString("name", "")),
                extractChunkOrderFromName(b.optString("name", ""))
        ));
        List<String> ids = new ArrayList<>();
        for (JSONObject n : nodes) {
            String id = n.optString("id", "");
            if (!id.isEmpty()) ids.add(id);
        }
        return ids;
    }

    public List<String> listAlbumPhotoIdsFallback(String albumId) throws IOException, JSONException {
        List<String> ids = listAlbumChildIds(albumId);
        if (!ids.isEmpty()) return ids;

        HttpUrl url = baseDriveBuilder("/nodes/" + albumId).build();
        String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 6, 1.5, 8.0);
        JSONObject node = new JSONObject(raw);
        JSONObject props = node.optJSONObject("collectionProperties");
        if (props != null) {
            JSONArray covers = props.optJSONArray("covers");
            if (covers != null) {
                for (int i = 0; i < covers.length(); i++) {
                    JSONObject c = covers.optJSONObject(i);
                    if (c != null) {
                        String id = c.optString("id", "");
                        if (!id.isEmpty()) ids.add(id);
                    }
                }
            }
        }
        return ids;
    }

    private static int extractChunkOrderFromName(String name) {
        String noExt = name.endsWith(".png") ? name.substring(0, name.length() - 4) : name;
        String[] parts = noExt.split(",");
        if (parts.length >= 3) {
            try {
                return Integer.parseInt(parts[parts.length - 2]);
            } catch (NumberFormatException ignored) {
            }
        }
        return Integer.MAX_VALUE;
    }

    public void patchNodeDateTo2000(String nodeId) throws IOException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("createdDate", "2000-01-01T00:00:00.000Z");
            payload.put("resourceVersion", "V2");
            payload.put("ContentType", "JSON");
        } catch (JSONException e) {
            throw new IOException(e);
        }
        RequestBody body = RequestBody.create(payload.toString(), JSON_MEDIA);
        try {
            executeWithBackoff(
                    () -> new Request.Builder().url(driveUrl + "/nodes/" + nodeId).patch(body).build(),
                    3, 1.5, 5.0);
        } catch (IOException ignored) {
        }
    }

    public void deleteAlbumAndChildren(String albumId, List<String> childIds) throws IOException {
        if (childIds != null && !childIds.isEmpty()) {
            trash(childIds, "");
        }
        if (albumId != null && !albumId.isEmpty()) {
            JSONObject payload = new JSONObject();
            try {
                payload.put("status", "TRASH");
                payload.put("resourceVersion", "V2");
                payload.put("ContentType", "JSON");
            } catch (JSONException e) {
                throw new IOException(e);
            }
            RequestBody body = RequestBody.create(payload.toString(), JSON_MEDIA);
            try {
                executeWithBackoff(
                        () -> new Request.Builder().url(driveUrl + "/nodes/" + albumId).patch(body).build(),
                        4, 1.5, 8.0);
            } catch (IOException e) {
                emitLog("[TRASH ALBUM FALLBACK] PATCH status=TRASH fehlgeschlagen, versuche /trash: " + e.getMessage());
                trash(Collections.singletonList(albumId), "");
            }
        }
    }

    public void download(List<String> nodeIds, File outDir) throws IOException {
        if (!outDir.exists() && !outDir.mkdirs()) {
            throw new IOException("Cannot create output directory: " + outDir);
        }
        String ownerId = rootNode != null ? rootNode.optString("ownerId", "") : "";

        for (String nodeId : nodeIds) {
            HttpUrl url = HttpUrl.parse(driveUrl + "/nodes/" + nodeId + "/contentRedirection")
                    .newBuilder()
                    .addQueryParameter("querySuffix", "?download=true")
                    .addQueryParameter("ownerId", ownerId)
                    .build();
            emitLog("[DOWNLOAD REQ] nodeId=" + nodeId + " -> " + url);
            Request req = new Request.Builder().url(url).get().build();
            try (Response resp = httpClient.newCall(req).execute()) {
                String contentType = resp.header("Content-Type", "(unbekannt)");
                String disposition = resp.header("Content-Disposition", "");
                emitLog("[DOWNLOAD RESP] nodeId=" + nodeId + " code=" + resp.code() + " type=" + contentType);
                if (!resp.isSuccessful() || resp.body() == null) {
                    emitLog("[DOWNLOAD FAIL] nodeId=" + nodeId + " HTTP " + resp.code());
                    continue;
                }
                String fileName = extractFilename(disposition, nodeId + ".bin");
                File target = new File(outDir, nodeId + "_" + fileName);
                long written = writeStreamToFile(resp.body(), target);
                emitLog("[DOWNLOAD OK] " + target.getAbsolutePath() + " (" + written + " Bytes)");
            }
        }
    }

    public void downloadImages(List<String> nodeIds, File outDir) throws IOException {
        emitLog("[DOWNLOAD] Lade " + nodeIds.size() + " Bilder nach " + outDir.getAbsolutePath());
        download(nodeIds, outDir);
    }

    public void downloadImagesToGallery(List<String> nodeIds, Context context, String subFolder) throws IOException {
        String targetSubFolder = (subFolder == null || subFolder.isBlank()) ? "apHack" : subFolder;
        emitLog("[DOWNLOAD] Lade " + nodeIds.size() + " Bilder in MediaStore Pictures/" + targetSubFolder);
        String ownerId = rootNode != null ? rootNode.optString("ownerId", "") : "";

        for (String nodeId : nodeIds) {
            HttpUrl url = HttpUrl.parse(driveUrl + "/nodes/" + nodeId + "/contentRedirection")
                    .newBuilder()
                    .addQueryParameter("querySuffix", "?download=true")
                    .addQueryParameter("ownerId", ownerId)
                    .build();
            emitLog("[DOWNLOAD REQ] nodeId=" + nodeId + " -> " + url);
            Request req = new Request.Builder().url(url).get().build();
            try (Response resp = httpClient.newCall(req).execute()) {
                String contentType = resp.header("Content-Type", "image/jpeg");
                String disposition = resp.header("Content-Disposition", "");
                emitLog("[DOWNLOAD RESP] nodeId=" + nodeId + " code=" + resp.code() + " type=" + contentType);
                if (!resp.isSuccessful() || resp.body() == null) {
                    emitLog("[DOWNLOAD FAIL] nodeId=" + nodeId + " HTTP " + resp.code());
                    continue;
                }
                String fileName = extractFilename(disposition, nodeId + ".jpg");
                String displayName = nodeId + "_" + fileName;
                long written = writeBodyToMediaStore(context, resp.body(), displayName, contentType, targetSubFolder);
                emitLog("[DOWNLOAD OK] MediaStore Pictures/" + targetSubFolder + "/" + displayName + " (" + written + " Bytes)");
            }
        }
    }

    private long writeBodyToMediaStore(
            Context context,
            ResponseBody body,
            String displayName,
            String mimeType,
            String subFolder
    ) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Images.Media.MIME_TYPE,
                (mimeType == null || mimeType.isBlank() || "(unbekannt)".equals(mimeType)) ? "image/jpeg" : mimeType);

        Uri collection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                ? MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + subFolder);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
        }

        Uri itemUri = resolver.insert(collection, values);
        if (itemUri == null) {
            throw new IOException("MediaStore-Eintrag konnte nicht erstellt werden");
        }

        long total = 0L;
        try (InputStream is = body.byteStream(); OutputStream os = resolver.openOutputStream(itemUri)) {
            if (os == null) {
                throw new IOException("OutputStream für MediaStore-URI ist null");
            }
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) != -1) {
                os.write(buf, 0, n);
                total += n;
            }
            os.flush();
        } catch (IOException e) {
            resolver.delete(itemUri, null, null);
            throw e;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(itemUri, done, null, null);
        }
        return total;
    }

    public String uploadFile(File file, String parentNodeId) throws IOException {
        HttpUrl url = HttpUrl.parse(cdproxyUrl).newBuilder()
                .addQueryParameter("name", file.getName())
                .addQueryParameter("kind", "FILE")
                .addQueryParameter("parentNodeId", parentNodeId)
                .build();

        RequestBody body = RequestBody.create(file, OCTET_MEDIA);
        return executeWithBackoff(
                () -> new Request.Builder().url(url).post(body).build(), 12, 2.0, 20.0);
    }

    public String uploadImage(File imageFile, String parentNodeId) throws IOException {
        String targetParent = (parentNodeId == null || parentNodeId.isBlank()) ? getRootId() : parentNodeId;
        emitLog("[UPLOAD] " + imageFile.getName() + " -> parentId=" + targetParent);
        return uploadFile(imageFile, targetParent);
    }

    public void trash(List<String> nodeIds, String filters) throws IOException {
        patchTrashBatches(nodeIds, "add", filters);
    }

    public void restore(List<String> nodeIds) throws IOException {
        patchTrashBatches(nodeIds, "remove", "");
    }

    private void patchTrashBatches(List<String> nodeIds, String op, String filters) throws IOException {
        for (int i = 0; i < nodeIds.size(); i += Constants.MAX_TRASH_BATCH) {
            List<String> batch = nodeIds.subList(i, Math.min(i + Constants.MAX_TRASH_BATCH, nodeIds.size()));
            JSONObject payload = new JSONObject();
            try {
                payload.put("recurse", "true");
                payload.put("op", op);
                payload.put("filters", filters);
                payload.put("conflictResolution", "RENAME");
                payload.put("value", new JSONArray(batch));
                payload.put("resourceVersion", "V2");
                payload.put("ContentType", "JSON");
            } catch (JSONException e) {
                throw new IOException(e);
            }
            RequestBody body = RequestBody.create(payload.toString(), JSON_MEDIA);
            String resp = executeWithBackoff(
                    () -> new Request.Builder().url(driveUrl + "/trash").patch(body).build(),
                    12, 2.0, 20.0);
            try {
                JSONObject json = new JSONObject(resp);
                JSONObject errorMap = json.optJSONObject("errorMap");
                if (errorMap != null && errorMap.length() > 0) {
                    throw new IOException("Trash abgelehnt: " + errorMap.toString());
                }
            } catch (JSONException ignored) {
            }
        }
    }

    public void deletePermanent(List<String> nodeIds) throws IOException {
        for (int i = 0; i < nodeIds.size(); i += Constants.MAX_PURGE_BATCH) {
            List<String> batch = nodeIds.subList(i, Math.min(i + Constants.MAX_PURGE_BATCH, nodeIds.size()));
            JSONObject payload = new JSONObject();
            try {
                payload.put("recurse", "false");
                payload.put("nodeIds", new JSONArray(batch));
                payload.put("resourceVersion", "V2");
                payload.put("ContentType", "JSON");
            } catch (JSONException e) {
                throw new IOException(e);
            }
            RequestBody body = RequestBody.create(payload.toString(), JSON_MEDIA);
            executeWithBackoff(
                    () -> new Request.Builder().url(driveUrl + "/bulk/nodes/purge").post(body).build(),
                    12, 2.0, 20.0);
        }
    }

    public void setFavorite(List<String> nodeIds, boolean favorite) throws IOException {
        patchSettings(nodeIds, "favorite", favorite);
    }

    public void setHidden(List<String> nodeIds, boolean hidden) throws IOException {
        patchSettings(nodeIds, "hidden", hidden);
    }

    private void patchSettings(List<String> nodeIds, String key, boolean value) throws IOException {
        for (String nodeId : nodeIds) {
            JSONObject settings = new JSONObject();
            JSONObject payload = new JSONObject();
            try {
                settings.put(key, value);
                payload.put("settings", settings);
                payload.put("resourceVersion", "V2");
                payload.put("ContentType", "JSON");
            } catch (JSONException e) {
                throw new IOException(e);
            }
            RequestBody body = RequestBody.create(payload.toString(), JSON_MEDIA);
            executeWithBackoff(
                    () -> new Request.Builder().url(driveUrl + "/nodes/" + nodeId).patch(body).build(),
                    12, 2.0, 20.0);
        }
    }

    public JSONObject createAlbum(String albumName, List<String> nodeIds) throws IOException, JSONException {
        JSONObject createPayload = new JSONObject()
                .put("kind", "VISUAL_COLLECTION")
                .put("name", albumName)
                .put("resourceVersion", "V2")
                .put("ContentType", "JSON");

        String raw = executeWithBackoff(
                () -> new Request.Builder().url(driveUrl + "/nodes")
                        .post(RequestBody.create(createPayload.toString(), JSON_MEDIA)).build(),
                12, 2.0, 20.0);
        JSONObject created = new JSONObject(raw);
        String albumId = created.optString("id");
        if (!albumId.isEmpty() && nodeIds != null && !nodeIds.isEmpty()) {
            modifyAlbumChildren(albumId, nodeIds, "add");
        }
        return created;
    }

    public void modifyAlbumChildren(String albumId, List<String> nodeIds, String op) throws IOException {
        if (nodeIds == null || nodeIds.isEmpty()) {
            return;
        }
        final int batchSize = 25;
        for (int start = 0; start < nodeIds.size(); start += batchSize) {
            int end = Math.min(start + batchSize, nodeIds.size());
            List<String> batch = nodeIds.subList(start, end);
            JSONObject payload = new JSONObject();
            try {
                payload.put("op", op);
                payload.put("value", new JSONArray(batch));
                payload.put("resourceVersion", "V2");
                payload.put("ContentType", "JSON");
            } catch (JSONException e) {
                throw new IOException(e);
            }
            RequestBody body = RequestBody.create(payload.toString(), JSON_MEDIA);
            executeWithBackoff(
                    () -> new Request.Builder().url(driveUrl + "/nodes/" + albumId + "/children").patch(body).build(),
                    12, 2.0, 20.0);
        }
    }

    public void renameAlbum(String albumId, String newName) throws IOException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("name", newName);
            payload.put("resourceVersion", "V2");
            payload.put("ContentType", "JSON");
        } catch (JSONException e) {
            throw new IOException(e);
        }
        RequestBody body = RequestBody.create(payload.toString(), JSON_MEDIA);
        executeWithBackoff(
                () -> new Request.Builder().url(driveUrl + "/nodes/" + albumId).patch(body).build(),
                12, 2.0, 20.0);
    }

    public String aggregations(String category) throws IOException, JSONException {
        if ("all".equals(category)) {
            HttpUrl url = baseDriveBuilder("/search")
                    .addQueryParameter("limit", "1")
                    .addQueryParameter("lowResThumbnail", "true")
                    .addQueryParameter("searchContext", "all")
                    .addQueryParameter("groupByForTime", "year")
                    .build();
            String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 12, 2.0, 20.0);
            return new JSONObject(raw).optJSONObject("aggregations") != null
                    ? new JSONObject(raw).getJSONObject("aggregations").toString()
                    : "{}";
        }
        if (!Constants.AGGREGATION_CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("Invalid category: " + category);
        }
        HttpUrl url = HttpUrl.parse(driveUrl + "/search/aggregation").newBuilder()
                .addQueryParameter("aggregationContext", "all")
                .addQueryParameter("category", category)
                .addQueryParameter("resourceVersion", "V2")
                .addQueryParameter("ContentType", "JSON")
                .build();
        String raw = executeWithBackoff(() -> new Request.Builder().url(url).get().build(), 12, 2.0, 20.0);
        JSONObject agg = new JSONObject(raw).optJSONObject("aggregations");
        return agg != null ? agg.toString() : "{}";
    }

    private void appendData(JSONObject response, List<JSONObject> target) {
        JSONArray arr = response.optJSONArray("data");
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item != null) target.add(item);
        }
    }

    private String extractFilename(String disposition, String fallback) {
        for (String part : disposition.split(";")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("filename=")) {
                return trimmed.substring("filename=".length()).replace("\"", "");
            }
        }
        return fallback;
    }

    private long writeStreamToFile(ResponseBody body, File target) throws IOException {
        long total = 0L;
        try (InputStream is = body.byteStream(); FileOutputStream fos = new FileOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) != -1) {
                fos.write(buf, 0, n);
                total += n;
            }
        }
        return total;
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}
