package com.dualsub.player;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight zero-dependency Matroska (EBML / MKV) helper.
 * - Inspects embedded audio & subtitle tracks in milliseconds without reading media frames.
 * - Extracts embedded text subtitle tracks (S_TEXT/UTF8, S_TEXT/ASS, S_TEXT/SSA, S_TEXT/WEBVTT)
 *   as clean SRT strings while skipping video/audio payloads via FileChannel seeking.
 * - Builds an equal-length patched Tracks element (reordering the selected audio TrackEntry
 *   first and updating FlagDefault) so LocalMediaServer can switch embedded MKV audio tracks
 *   with zero offset shift and intact HTTP 206 Range seeking.
 */
public class MkvTrackHelper {

    private static final long ID_SEGMENT = 0x18538067L;
    private static final long ID_INFO = 0x1549A966L;
    private static final long ID_TIMESTAMP_SCALE = 0x2AD7B1L;
    private static final long ID_TRACKS = 0x1654AE6BL;
    private static final long ID_TRACK_ENTRY = 0xAEL;
    private static final long ID_TRACK_NUMBER = 0xD7L;
    private static final long ID_TRACK_TYPE = 0x83L;
    private static final long ID_FLAG_DEFAULT = 0x88L;
    private static final long ID_NAME = 0x536EL;
    private static final long ID_LANGUAGE = 0x22B59CL;
    private static final long ID_LANGUAGE_BCP47 = 0x22B59DL;
    private static final long ID_CODEC_ID = 0x86L;
    private static final long ID_AUDIO = 0xE1L;
    private static final long ID_CHANNELS = 0x9FL;
    private static final long ID_CLUSTER = 0x1F43B675L;
    private static final long ID_CLUSTER_TS = 0xE7L;
    private static final long ID_SIMPLE_BLOCK = 0xA3L;
    private static final long ID_BLOCK_GROUP = 0xA0L;
    private static final long ID_BLOCK = 0xA1L;
    private static final long ID_BLOCK_DURATION = 0x9BL;

    private static final long UNKNOWN_SIZE = -1L;

    public static class TrackInfo {
        public int trackNumber;
        public int trackType; // 1=video, 2=audio, 17=subtitle
        public String lang = "";
        public String name = "";
        public String codec = "";
        public int channels = 0;
        public boolean isDefault = true;
        // Byte positions relative to the Tracks element content
        public int relStart;
        public int relLength;
        // Byte position of FlagDefault value byte relative to Tracks content (-1 if absent)
        public int flagDefaultValOffset = -1;
        public int flagDefaultValLen = 0;
    }

    public static class TracksPatch {
        public final long contentOffset;
        public final byte[] patchedContent;

        public TracksPatch(long contentOffset, byte[] patchedContent) {
            this.contentOffset = contentOffset;
            this.patchedContent = patchedContent;
        }
    }

    private static class Cue {
        long startMs;
        long endMs;
        String text;

        Cue(long startMs, long endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    private static class Header {
        long id;
        long size;
        long dataOffset;
        long endOffset; // -1 if unknown
    }

    private static class Vint {
        long value;
        int length;
    }

    public static String inspectTracksJson(Context context, long mediaId) {
        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        return inspectTracksJson(context.getContentResolver(), uri);
    }

    public static String inspectTracksJson(ContentResolver resolver, Uri uri) {
        try (AssetFileDescriptor afd = resolver.openAssetFileDescriptor(uri, "r")) {
            if (afd == null) return emptyTracksJson();
            try (FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
                return inspectTracksFromChannel(fis.getChannel(), afd.getStartOffset(), effectiveLength(afd, fis));
            }
        } catch (Exception e) {
            return emptyTracksJson();
        }
    }

    public static String inspectTracksFromChannel(FileChannel ch, long baseOffset, long totalLen) {
        try {
            long fileEnd = baseOffset + totalLen;
            ch.position(baseOffset);
            if (!isEbmlHeader(ch, fileEnd)) return emptyTracksJson();

            Header seg = findTopLevelSegment(ch, baseOffset, fileEnd);
            if (seg == null) return emptyTracksJson();

            long segEnd = seg.endOffset > 0 ? Math.min(seg.endOffset, fileEnd) : fileEnd;
            ch.position(seg.dataOffset);

            while (ch.position() < segEnd) {
                Header h = readElementHeader(ch, segEnd);
                if (h == null) break;
                if (h.id == ID_TRACKS) {
                    if (h.size <= 0 || h.size > 2 * 1024 * 1024) break;
                    byte[] tracksBytes = readBytes(ch, h.dataOffset, (int) h.size);
                    List<TrackInfo> tracks = parseTracksBytes(tracksBytes);
                    return tracksToJson(tracks);
                }
                if (h.id == ID_CLUSTER) break; // Tracks normally precedes first Cluster
                if (h.endOffset <= ch.position() || h.endOffset < 0) break;
                ch.position(h.endOffset);
            }
        } catch (Exception ignored) {
        }
        return emptyTracksJson();
    }

    public static TracksPatch buildAudioTrackPatch(Context context, long mediaId, int desiredTrackNumber) {
        if (desiredTrackNumber <= 0) return null;
        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        try (AssetFileDescriptor afd = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (afd == null) return null;
            try (FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
                return buildAudioTrackPatch(fis.getChannel(), afd.getStartOffset(), effectiveLength(afd, fis), desiredTrackNumber);
            }
        } catch (Exception e) {
            return null;
        }
    }

    public static TracksPatch buildAudioTrackPatch(FileChannel ch, long baseOffset, long totalLen, int desiredTrackNumber) {
        try {
            long fileEnd = baseOffset + totalLen;
            ch.position(baseOffset);
            if (!isEbmlHeader(ch, fileEnd)) return null;

            Header seg = findTopLevelSegment(ch, baseOffset, fileEnd);
            if (seg == null) return null;
            long segEnd = seg.endOffset > 0 ? Math.min(seg.endOffset, fileEnd) : fileEnd;
            ch.position(seg.dataOffset);

            while (ch.position() < segEnd) {
                Header h = readElementHeader(ch, segEnd);
                if (h == null) break;
                if (h.id == ID_TRACKS) {
                    if (h.size <= 0 || h.size > 2 * 1024 * 1024) return null;
                    byte[] raw = readBytes(ch, h.dataOffset, (int) h.size);
                    List<TrackInfo> tracks = parseTracksBytes(raw);
                    List<TrackInfo> audioTracks = new ArrayList<>();
                    TrackInfo target = null;
                    for (TrackInfo t : tracks) {
                        if (t.trackType == 2) {
                            audioTracks.add(t);
                            if (t.trackNumber == desiredTrackNumber) target = t;
                        }
                    }
                    if (target == null || audioTracks.size() < 2) return null;

                    // Patch FlagDefault in-place (1 -> 0 for other audio tracks, 0 -> 1 for target)
                    byte[] patchedCopy = raw.clone();
                    for (TrackInfo t : audioTracks) {
                        if (t.flagDefaultValOffset >= 0 && t.flagDefaultValLen >= 1) {
                            int pos = t.flagDefaultValOffset + t.flagDefaultValLen - 1;
                            if (pos >= 0 && pos < patchedCopy.length) {
                                patchedCopy[pos] = (byte) (t.trackNumber == desiredTrackNumber ? 1 : 0);
                            }
                        }
                    }

                    // Also reorder audio TrackEntry blocks so the chosen audio track appears FIRST.
                    // Because we only permute existing TrackEntry slices (keeping all non-audio slices
                    // untouched), total length of Tracks content is IDENTICAL — zero offset shift!
                    int firstAudioRel = audioTracks.get(0).relStart;
                    int lastAudioEnd = audioTracks.get(audioTracks.size() - 1).relStart
                            + audioTracks.get(audioTracks.size() - 1).relLength;

                    // Check if audio entries are contiguous (common in MKV). If non-contiguous,
                    // swap target bytes with first audio entry only when same length, else keep FlagDefault patch.
                    boolean contiguous = true;
                    for (int i = 1; i < audioTracks.size(); i++) {
                        TrackInfo prev = audioTracks.get(i - 1);
                        if (prev.relStart + prev.relLength != audioTracks.get(i).relStart) {
                            contiguous = false;
                            break;
                        }
                    }

                    if (contiguous && target != audioTracks.get(0)) {
                        byte[] reordered = patchedCopy.clone();
                        int writePos = firstAudioRel;
                        // Write target first
                        System.arraycopy(patchedCopy, target.relStart, reordered, writePos, target.relLength);
                        writePos += target.relLength;
                        // Write remaining audio tracks in original order
                        for (TrackInfo t : audioTracks) {
                            if (t.trackNumber == desiredTrackNumber) continue;
                            System.arraycopy(patchedCopy, t.relStart, reordered, writePos, t.relLength);
                            writePos += t.relLength;
                        }
                        if (writePos == lastAudioEnd) {
                            return new TracksPatch(h.dataOffset - baseOffset, reordered);
                        }
                    }
                    return new TracksPatch(h.dataOffset - baseOffset, patchedCopy);
                }
                if (h.id == ID_CLUSTER) break;
                if (h.endOffset <= ch.position() || h.endOffset < 0) break;
                ch.position(h.endOffset);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String extractSubtitleAsSrt(Context context, long mediaId, int targetTrackNumber) {
        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        try (AssetFileDescriptor afd = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (afd == null) return "";
            try (FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
                return extractSubtitleFromChannel(fis.getChannel(), afd.getStartOffset(), effectiveLength(afd, fis), targetTrackNumber);
            }
        } catch (Exception e) {
            return "";
        }
    }

    public static String extractSubtitleFromChannel(FileChannel ch, long baseOffset, long totalLen, int targetTrackNumber) {
        try {
            long fileEnd = baseOffset + totalLen;
            ch.position(baseOffset);
            if (!isEbmlHeader(ch, fileEnd)) return "";

            Header seg = findTopLevelSegment(ch, baseOffset, fileEnd);
            if (seg == null) return "";
            long segEnd = seg.endOffset > 0 ? Math.min(seg.endOffset, fileEnd) : fileEnd;

            long timestampScaleNs = 1_000_000L; // default 1ms per tick
            String codecId = "";
            ch.position(seg.dataOffset);

            List<Cue> cues = new ArrayList<>();
            while (ch.position() < segEnd) {
                long elStart = ch.position();
                Header h = readElementHeader(ch, segEnd);
                if (h == null) break;
                long nextTop = h.endOffset > 0 ? Math.min(h.endOffset, segEnd) : segEnd;

                if (h.id == ID_INFO && h.size > 0 && h.size <= 512 * 1024) {
                    long ts = parseTimestampScale(readBytes(ch, h.dataOffset, (int) h.size));
                    if (ts > 0) timestampScaleNs = ts;
                } else if (h.id == ID_TRACKS && h.size > 0 && h.size <= 2 * 1024 * 1024) {
                    List<TrackInfo> tracks = parseTracksBytes(readBytes(ch, h.dataOffset, (int) h.size));
                    for (TrackInfo t : tracks) {
                        if (t.trackNumber == targetTrackNumber) {
                            codecId = t.codec;
                            break;
                        }
                    }
                    if (!isSupportedTextSub(codecId)) return "";
                } else if (h.id == ID_CLUSTER) {
                    if (codecId.isEmpty() || !isSupportedTextSub(codecId)) return "";
                    scanClusterForSubtitles(ch, h.dataOffset, nextTop, targetTrackNumber, codecId, timestampScaleNs, cues);
                    if (cues.size() >= 20000) break;
                }

                if (nextTop <= elStart) break;
                ch.position(nextTop);
            }

            if (cues.isEmpty()) return "";
            Collections.sort(cues, Comparator.comparingLong(c -> c.startMs));

            // Fill missing durations cleanly (up to next cue start or max 4s)
            for (int i = 0; i < cues.size(); i++) {
                Cue c = cues.get(i);
                if (c.endMs <= c.startMs) {
                    long fallback = c.startMs + 3000L;
                    if (i + 1 < cues.size()) {
                        long nextStart = cues.get(i + 1).startMs - 50L;
                        if (nextStart > c.startMs + 250L && nextStart < fallback) fallback = nextStart;
                    }
                    c.endMs = fallback;
                }
            }

            StringBuilder srt = new StringBuilder();
            for (int i = 0; i < cues.size(); i++) {
                Cue c = cues.get(i);
                srt.append(i + 1).append('\n')
                        .append(formatSrtTime(c.startMs))
                        .append(" --> ")
                        .append(formatSrtTime(c.endMs)).append('\n')
                        .append(c.text).append("\n\n");
            }
            return srt.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void scanClusterForSubtitles(
            FileChannel ch,
            long start,
            long end,
            int targetTrackNumber,
            String codecId,
            long tsScaleNs,
            List<Cue> out
    ) throws IOException {
        long clusterTs = 0;
        ch.position(start);
        while (ch.position() < end) {
            long elStart = ch.position();
            Header h = readElementHeader(ch, end);
            if (h == null) break;
            long next = h.endOffset > 0 ? Math.min(h.endOffset, end) : end;

            if (h.id == ID_CLUSTER_TS && h.size > 0 && h.size <= 8) {
                clusterTs = readUint(ch, (int) h.size);
            } else if (h.id == ID_SIMPLE_BLOCK && h.size > 4 && h.size <= 512 * 1024) {
                Cue c = parseBlockPayload(ch, h.dataOffset, (int) h.size, clusterTs, -1, targetTrackNumber, codecId, tsScaleNs);
                if (c != null) out.add(c);
            } else if (h.id == ID_BLOCK_GROUP && h.size > 0 && h.size <= 1024 * 1024) {
                Cue c = parseBlockGroup(ch, h.dataOffset, next, clusterTs, targetTrackNumber, codecId, tsScaleNs);
                if (c != null) out.add(c);
            }

            if (next <= elStart) break;
            ch.position(next);
        }
    }

    private static Cue parseBlockGroup(
            FileChannel ch,
            long start,
            long end,
            long clusterTs,
            int targetTrackNumber,
            String codecId,
            long tsScaleNs
    ) throws IOException {
        long blockOffset = -1;
        int blockSize = 0;
        long durationTicks = -1;
        ch.position(start);
        while (ch.position() < end) {
            long elStart = ch.position();
            Header h = readElementHeader(ch, end);
            if (h == null) break;
            long next = h.endOffset > 0 ? Math.min(h.endOffset, end) : end;
            if (h.id == ID_BLOCK && h.size > 4 && h.size <= 512 * 1024) {
                blockOffset = h.dataOffset;
                blockSize = (int) h.size;
            } else if (h.id == ID_BLOCK_DURATION && h.size > 0 && h.size <= 8) {
                durationTicks = readUint(ch, (int) h.size);
            }
            if (next <= elStart) break;
            ch.position(next);
        }
        if (blockOffset < 0) return null;
        return parseBlockPayload(ch, blockOffset, blockSize, clusterTs, durationTicks, targetTrackNumber, codecId, tsScaleNs);
    }

    private static Cue parseBlockPayload(
            FileChannel ch,
            long dataOffset,
            int size,
            long clusterTs,
            long durationTicks,
            int targetTrackNumber,
            String codecId,
            long tsScaleNs
    ) throws IOException {
        // Peek only first 16 bytes to check track number before reading full payload!
        ch.position(dataOffset);
        int peekLen = Math.min(16, size);
        byte[] head = readFully(ch, peekLen);
        Vint trackVint = readVintFromBytes(head, 0, false);
        if (trackVint == null || (int) trackVint.value != targetTrackNumber) return null;

        int headerBytes = trackVint.length + 3; // vint + int16 relTs + uint8 flags
        if (size <= headerBytes) return null;

        int relTs = (head[trackVint.length] << 8) | (head[trackVint.length + 1] & 0xFF);
        byte[] textBytes = readBytes(ch, dataOffset + headerBytes, size - headerBytes);
        String rawText = new String(textBytes, StandardCharsets.UTF_8).trim();
        if (rawText.isEmpty()) return null;

        String cleaned = cleanSubtitleText(rawText, codecId);
        if (cleaned.isEmpty()) return null;

        long startMs = Math.max(0L, ((clusterTs + relTs) * tsScaleNs) / 1_000_000L);
        long endMs = durationTicks > 0 ? startMs + ((durationTicks * tsScaleNs) / 1_000_000L) : 0L;
        return new Cue(startMs, endMs, cleaned);
    }

    private static String cleanSubtitleText(String raw, String codecId) {
        String s = raw;
        if (codecId.startsWith("S_TEXT/ASS") || codecId.startsWith("S_TEXT/SSA")) {
            // Matroska ASS block format: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
            int commas = 0;
            int idx = 0;
            while (idx < s.length() && commas < 8) {
                if (s.charAt(idx) == ',') commas++;
                idx++;
            }
            if (commas == 8 && idx < s.length()) {
                s = s.substring(idx);
            }
            s = s.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ");
        }
        // Strip ASS override tags like {\an8}, {\pos(x,y)}, {\c&H...&}
        s = s.replaceAll("\\{\\\\[^}]*}", "").replace("\r\n", "\n").replace("\r", "\n").trim();
        return s;
    }

    private static boolean isSupportedTextSub(String codec) {
        if (codec == null) return false;
        return codec.equals("S_TEXT/UTF8")
                || codec.equals("S_TEXT/ASS")
                || codec.equals("S_TEXT/SSA")
                || codec.equals("S_TEXT/WEBVTT");
    }

    private static List<TrackInfo> parseTracksBytes(byte[] data) {
        List<TrackInfo> list = new ArrayList<>();
        int pos = 0;
        while (pos < data.length) {
            Vint idV = readVintFromBytes(data, pos, true);
            if (idV == null) break;
            int szPos = pos + idV.length;
            Vint szV = readVintFromBytes(data, szPos, false);
            if (szV == null) break;
            int dataStart = szPos + szV.length;
            int dataEnd = szV.value == UNKNOWN_SIZE ? data.length : (int) Math.min(data.length, dataStart + szV.value);
            if (idV.value == ID_TRACK_ENTRY) {
                TrackInfo info = parseTrackEntry(data, dataStart, dataEnd);
                info.relStart = pos;
                info.relLength = dataEnd - pos;
                if (info.trackNumber > 0) list.add(info);
            }
            if (dataEnd <= pos) break;
            pos = dataEnd;
        }
        return list;
    }

    private static TrackInfo parseTrackEntry(byte[] data, int start, int end) {
        TrackInfo t = new TrackInfo();
        int pos = start;
        while (pos < end) {
            Vint idV = readVintFromBytes(data, pos, true);
            if (idV == null) break;
            int szPos = pos + idV.length;
            Vint szV = readVintFromBytes(data, szPos, false);
            if (szV == null) break;
            int dStart = szPos + szV.length;
            int dEnd = szV.value == UNKNOWN_SIZE ? end : (int) Math.min(end, dStart + szV.value);
            int dLen = dEnd - dStart;

            long id = idV.value;
            if (id == ID_TRACK_NUMBER && dLen > 0 && dLen <= 8) {
                t.trackNumber = (int) readUintFromBytes(data, dStart, dLen);
            } else if (id == ID_TRACK_TYPE && dLen > 0 && dLen <= 8) {
                t.trackType = (int) readUintFromBytes(data, dStart, dLen);
            } else if (id == ID_FLAG_DEFAULT && dLen > 0 && dLen <= 8) {
                t.isDefault = readUintFromBytes(data, dStart, dLen) != 0;
                t.flagDefaultValOffset = dStart;
                t.flagDefaultValLen = dLen;
            } else if (id == ID_NAME && dLen > 0) {
                t.name = new String(data, dStart, dLen, StandardCharsets.UTF_8).trim();
            } else if ((id == ID_LANGUAGE || id == ID_LANGUAGE_BCP47) && dLen > 0) {
                String lang = new String(data, dStart, dLen, StandardCharsets.UTF_8).trim();
                if (!lang.isEmpty() && (t.lang.isEmpty() || id == ID_LANGUAGE_BCP47)) {
                    t.lang = lang;
                }
            } else if (id == ID_CODEC_ID && dLen > 0) {
                t.codec = new String(data, dStart, dLen, StandardCharsets.UTF_8).trim();
            } else if (id == ID_AUDIO && dLen > 0) {
                int ap = dStart;
                while (ap < dEnd) {
                    Vint aid = readVintFromBytes(data, ap, true);
                    if (aid == null) break;
                    Vint asz = readVintFromBytes(data, ap + aid.length, false);
                    if (asz == null) break;
                    int adStart = ap + aid.length + asz.length;
                    int adEnd = (int) Math.min(dEnd, adStart + asz.value);
                    if (aid.value == ID_CHANNELS && adEnd > adStart && adEnd - adStart <= 8) {
                        t.channels = (int) readUintFromBytes(data, adStart, adEnd - adStart);
                    }
                    if (adEnd <= ap) break;
                    ap = adEnd;
                }
            }

            if (dEnd <= pos) break;
            pos = dEnd;
        }
        return t;
    }

    private static long parseTimestampScale(byte[] data) {
        int pos = 0;
        while (pos < data.length) {
            Vint idV = readVintFromBytes(data, pos, true);
            if (idV == null) break;
            Vint szV = readVintFromBytes(data, pos + idV.length, false);
            if (szV == null) break;
            int dStart = pos + idV.length + szV.length;
            int dEnd = szV.value == UNKNOWN_SIZE ? data.length : (int) Math.min(data.length, dStart + szV.value);
            if (idV.value == ID_TIMESTAMP_SCALE && dEnd > dStart && dEnd - dStart <= 8) {
                return readUintFromBytes(data, dStart, dEnd - dStart);
            }
            if (dEnd <= pos) break;
            pos = dEnd;
        }
        return 1_000_000L;
    }

    private static String tracksToJson(List<TrackInfo> tracks) {
        try {
            JSONArray audio = new JSONArray();
            JSONArray subs = new JSONArray();
            for (TrackInfo t : tracks) {
                if (t.trackType == 2) {
                    JSONObject o = new JSONObject();
                    o.put("trackNumber", t.trackNumber);
                    o.put("lang", prettyLang(t.lang));
                    o.put("langCode", t.lang);
                    o.put("name", t.name);
                    o.put("codec", prettyCodec(t.codec));
                    o.put("channels", t.channels);
                    o.put("isDefault", t.isDefault);
                    audio.put(o);
                } else if (t.trackType == 17) {
                    JSONObject o = new JSONObject();
                    o.put("trackNumber", t.trackNumber);
                    o.put("lang", prettyLang(t.lang));
                    o.put("langCode", t.lang);
                    o.put("name", t.name);
                    o.put("codec", prettyCodec(t.codec));
                    o.put("isDefault", t.isDefault);
                    o.put("supported", isSupportedTextSub(t.codec));
                    subs.put(o);
                }
            }
            JSONObject root = new JSONObject();
            root.put("audio", audio);
            root.put("subtitles", subs);
            return root.toString();
        } catch (Exception e) {
            return emptyTracksJson();
        }
    }

    private static String emptyTracksJson() {
        return "{\"audio\":[],\"subtitles\":[]}";
    }

    private static String prettyLang(String code) {
        if (code == null || code.isEmpty() || "und".equalsIgnoreCase(code)) return "Unknown";
        switch (code.toLowerCase(Locale.ROOT)) {
            case "eng": case "en": return "English";
            case "mya": case "bur": case "my": return "Burmese";
            case "jpn": case "ja": return "Japanese";
            case "kor": case "ko": return "Korean";
            case "zho": case "chi": case "zh": return "Chinese";
            case "tha": case "th": return "Thai";
            case "hin": case "hi": return "Hindi";
            case "fra": case "fre": case "fr": return "French";
            case "spa": case "es": return "Spanish";
            case "deu": case "ger": case "de": return "German";
            case "rus": case "ru": return "Russian";
            case "ind": case "id": return "Indonesian";
            case "vie": case "vi": return "Vietnamese";
            default: return code.toUpperCase(Locale.ROOT);
        }
    }

    private static String prettyCodec(String codec) {
        if (codec == null) return "";
        switch (codec) {
            case "S_TEXT/UTF8": return "SRT";
            case "S_TEXT/ASS": return "ASS";
            case "S_TEXT/SSA": return "SSA";
            case "S_TEXT/WEBVTT": return "VTT";
            case "S_HDMV/PGS": return "PGS (Image)";
            case "S_VOBSUB": return "VobSub (Image)";
            case "A_AAC": return "AAC";
            case "A_OPUS": return "Opus";
            case "A_VORBIS": return "Vorbis";
            case "A_AC3": return "AC3";
            case "A_EAC3": return "EAC3";
            case "A_DTS": return "DTS";
            case "A_FLAC": return "FLAC";
            case "A_MPEG/L3": return "MP3";
            default: return codec.replaceFirst("^[AS]_", "");
        }
    }

    private static String formatSrtTime(long ms) {
        if (ms < 0) ms = 0;
        long h = ms / 3_600_000L;
        long m = (ms % 3_600_000L) / 60_000L;
        long s = (ms % 60_000L) / 1000L;
        long rem = ms % 1000L;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, rem);
    }

    private static boolean isEbmlHeader(FileChannel ch, long limit) throws IOException {
        if (ch.position() + 4 > limit) return false;
        byte[] sig = readFully(ch, 4);
        ch.position(ch.position() - 4);
        return (sig[0] & 0xFF) == 0x1A
                && (sig[1] & 0xFF) == 0x45
                && (sig[2] & 0xFF) == 0xDF
                && (sig[3] & 0xFF) == 0xA3;
    }

    private static Header findTopLevelSegment(FileChannel ch, long start, long limit) throws IOException {
        ch.position(start);
        for (int i = 0; i < 8 && ch.position() < limit; i++) {
            Header h = readElementHeader(ch, limit);
            if (h == null) return null;
            if (h.id == ID_SEGMENT) return h;
            if (h.endOffset <= ch.position() || h.endOffset < 0) return null;
            ch.position(h.endOffset);
        }
        return null;
    }

    private static Header readElementHeader(FileChannel ch, long limit) throws IOException {
        long start = ch.position();
        if (start >= limit) return null;
        int maxRead = (int) Math.min(16, limit - start);
        byte[] buf = readFully(ch, maxRead);
        Vint idV = readVintFromBytes(buf, 0, true);
        if (idV == null) return null;
        Vint szV = readVintFromBytes(buf, idV.length, false);
        if (szV == null) return null;
        Header h = new Header();
        h.id = idV.value;
        h.size = szV.value;
        h.dataOffset = start + idV.length + szV.length;
        h.endOffset = szV.value == UNKNOWN_SIZE ? -1L : h.dataOffset + szV.value;
        ch.position(h.dataOffset);
        return h;
    }

    private static Vint readVintFromBytes(byte[] buf, int offset, boolean keepMarker) {
        if (offset >= buf.length) return null;
        int first = buf[offset] & 0xFF;
        if (first == 0) return null;
        int mask = 0x80;
        int len = 1;
        while ((first & mask) == 0 && len <= 8) {
            mask >>= 1;
            len++;
        }
        if (len > 8 || offset + len > buf.length) return null;
        long val = keepMarker ? first : (first & (mask - 1));
        boolean allOnes = !keepMarker && (first & (mask - 1)) == (mask - 1);
        for (int i = 1; i < len; i++) {
            int b = buf[offset + i] & 0xFF;
            val = (val << 8) | b;
            if (b != 0xFF) allOnes = false;
        }
        Vint v = new Vint();
        v.value = (!keepMarker && allOnes) ? UNKNOWN_SIZE : val;
        v.length = len;
        return v;
    }

    private static long readUintFromBytes(byte[] buf, int off, int len) {
        long val = 0;
        for (int i = 0; i < len; i++) {
            val = (val << 8) | (buf[off + i] & 0xFF);
        }
        return val;
    }

    private static long readUint(FileChannel ch, int len) throws IOException {
        byte[] b = readFully(ch, len);
        return readUintFromBytes(b, 0, len);
    }

    private static byte[] readBytes(FileChannel ch, long pos, int len) throws IOException {
        ch.position(pos);
        return readFully(ch, len);
    }

    private static byte[] readFully(FileChannel ch, int len) throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(len);
        while (bb.hasRemaining()) {
            int r = ch.read(bb);
            if (r == -1) break;
        }
        if (bb.position() == len) return bb.array();
        byte[] trimmed = new byte[bb.position()];
        bb.flip();
        bb.get(trimmed);
        return trimmed;
    }

    private static long effectiveLength(AssetFileDescriptor afd, FileInputStream fis) throws IOException {
        long len = afd.getLength();
        if (len > 0) return len;
        return fis.getChannel().size() - afd.getStartOffset();
    }
}
