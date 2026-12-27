package com.dualsub.player;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Scans device videos via MediaStore and optionally matches .srt / .vtt subtitles
 * inside a user-linked SAF folder tree (persisted permission) without requiring
 * invasive MANAGE_EXTERNAL_STORAGE permission.
 */
public class MediaScanner {

    private static final Pattern MY_PATTERN = Pattern.compile(
            "(^|[._\\-\\s])(my|mm|mya|bur|burmese|myanmar)([._\\-\\s]|$)|မြန်မာ",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern EN_PATTERN = Pattern.compile(
            "(^|[._\\-\\s])(en|eng|english)([._\\-\\s]|$)",
            Pattern.CASE_INSENSITIVE
    );

    private static class SubEntry {
        final String name;
        final String baseKey;
        final Uri uri;
        final String lang; // "en" | "my" | ""

        SubEntry(String name, String baseKey, Uri uri, String lang) {
            this.name = name;
            this.baseKey = baseKey;
            this.uri = uri;
            this.lang = lang;
        }
    }

    public static String scanVideosAsJson(Context context, String linkedTreeUriStr) {
        Map<String, List<SubEntry>> subsByStem = new HashMap<>();
        if (linkedTreeUriStr != null && !linkedTreeUriStr.isEmpty()) {
            try {
                Uri treeUri = Uri.parse(linkedTreeUriStr);
                String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
                collectSubtitlesRecursive(context.getContentResolver(), treeUri, rootDocId, subsByStem, 0);
            } catch (Exception ignored) {
            }
        }

        JSONArray arr = new JSONArray();
        List<String> cols = new ArrayList<>();
        cols.add(MediaStore.Video.Media._ID);
        cols.add(MediaStore.Video.Media.DISPLAY_NAME);
        cols.add(MediaStore.Video.Media.TITLE);
        cols.add(MediaStore.Video.Media.DURATION);
        cols.add(MediaStore.Video.Media.SIZE);
        cols.add(MediaStore.Video.Media.WIDTH);
        cols.add(MediaStore.Video.Media.HEIGHT);
        cols.add(MediaStore.Video.Media.DATE_MODIFIED);
        cols.add(MediaStore.Video.Media.MIME_TYPE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cols.add(MediaStore.Video.Media.BUCKET_DISPLAY_NAME);
        }

        String sort = MediaStore.Video.Media.DATE_MODIFIED + " DESC";
        try (Cursor c = context.getContentResolver().query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                cols.toArray(new String[0]),
                null,
                null,
                sort
        )) {
            if (c != null) {
                int iId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID);
                int iName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME);
                int iTitle = c.getColumnIndexOrThrow(MediaStore.Video.Media.TITLE);
                int iDur = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION);
                int iSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE);
                int iW = c.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH);
                int iH = c.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT);
                int iMod = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED);
                int iMime = c.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE);
                int iBucket = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME) : -1;

                while (c.moveToNext()) {
                    long id = c.getLong(iId);
                    String name = c.getString(iName);
                    if (name == null || name.isEmpty()) name = c.getString(iTitle);
                    if (name == null) name = "Video " + id;
                    long dur = c.getLong(iDur);
                    long size = c.getLong(iSize);
                    if (size <= 0) continue;
                    int w = c.getInt(iW);
                    int h = c.getInt(iH);
                    long mod = c.getLong(iMod);
                    String mime = c.getString(iMime);
                    String folder = iBucket >= 0 ? c.getString(iBucket) : "";
                    if (folder == null || folder.isEmpty()) folder = "Videos";

                    String stem = stripExtension(name).toLowerCase(Locale.ROOT);
                    String enUri = "";
                    String enName = "";
                    String myUri = "";
                    String myName = "";

                    List<SubEntry> matches = subsByStem.get(stem);
                    if (matches != null) {
                        for (SubEntry se : matches) {
                            if ("my".equals(se.lang) && myUri.isEmpty()) {
                                myUri = se.uri.toString();
                                myName = se.name;
                            } else if ("en".equals(se.lang) && enUri.isEmpty()) {
                                enUri = se.uri.toString();
                                enName = se.name;
                            }
                        }
                        for (SubEntry se : matches) {
                            if (se.lang.isEmpty()) {
                                if (enUri.isEmpty()) {
                                    enUri = se.uri.toString();
                                    enName = se.name;
                                } else if (myUri.isEmpty()) {
                                    myUri = se.uri.toString();
                                    myName = se.name;
                                }
                            }
                        }
                    }

                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    o.put("name", name);
                    o.put("title", stripExtension(name));
                    o.put("durationMs", dur);
                    o.put("size", size);
                    o.put("width", w);
                    o.put("height", h);
                    o.put("dateModified", mod);
                    o.put("mime", mime != null ? mime : "video/mp4");
                    o.put("folder", folder);
                    if (!enUri.isEmpty()) {
                        o.put("enSubUri", enUri);
                        o.put("enSubName", enName);
                    }
                    if (!myUri.isEmpty()) {
                        o.put("mySubUri", myUri);
                        o.put("mySubName", myName);
                    }
                    arr.put(o);
                }
            }
        } catch (Exception ignored) {
        }
        return arr.toString();
    }

    private static void collectSubtitlesRecursive(
            ContentResolver cr,
            Uri treeUri,
            String docId,
            Map<String, List<SubEntry>> map,
            int depth
    ) {
        if (depth > 3) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        try (Cursor c = cr.query(childrenUri, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String childId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (name == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectSubtitlesRecursive(cr, treeUri, childId, map, depth + 1);
                } else {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (lower.endsWith(".srt") || lower.endsWith(".vtt")) {
                        String noExt = stripExtension(name);
                        String lang = "";
                        String baseKey = noExt.toLowerCase(Locale.ROOT);
                        if (MY_PATTERN.matcher(noExt).find()) {
                            lang = "my";
                            baseKey = stripLangSuffix(noExt).toLowerCase(Locale.ROOT);
                        } else if (EN_PATTERN.matcher(noExt).find()) {
                            lang = "en";
                            baseKey = stripLangSuffix(noExt).toLowerCase(Locale.ROOT);
                        }
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId);
                        List<SubEntry> list = map.computeIfAbsent(baseKey, k -> new ArrayList<>());
                        list.add(new SubEntry(name, baseKey, docUri, lang));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String stripLangSuffix(String stem) {
        return stem.replaceAll("(?i)[._\\-\\s]+(en|eng|english|my|mm|mya|bur|burmese|myanmar)$", "").trim();
    }
}
