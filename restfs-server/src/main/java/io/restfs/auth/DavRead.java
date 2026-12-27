package io.restfs.auth;

import io.restfs.storage.*;
import jakarta.servlet.http.*;
import org.springframework.http.HttpRange;
import org.springframework.http.MediaTypeFactory;

import java.io.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static io.restfs.auth.WebDavServlet.Failure;

final class DavRead {
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter
            .ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    record Info(boolean collection, long size, Long modified, String type, String tag) {
        static Info directory() { return new Info(true, 0, null, null, null); }
        String date() { return HTTP_DATE.format(Instant.ofEpochMilli(modified)); }
    }

    static String type(String name) {
        return MediaTypeFactory.getMediaType(name).map(Object::toString).orElse("application/octet-stream");
    }

    static Info listed(StorageBrowser.Item item) {
        return new Info(item.directory(), item.size(), item.modifiedAt(), type(item.name()), null);
    }

    static Info describe(StorageProvider provider, DavPath path, StorageBrowser.Item item) {
        if (item == null) return null;
        if (item.directory()) return listed(item);
        var meta = provider.stat(path.key()).orElseThrow(() -> new Failure(404));
        // Local and SFTP metadata may echo the path hash instead of a content version.
        boolean versioned = provider.type() == StorageType.S3 || provider.type() == StorageType.SMB;
        String tag = versioned && meta.reliableValidator() && meta.etag() != null
                ? "\"" + meta.etag() + "\"" : null;
        return new Info(false, meta.size(), item.modifiedAt(), type(item.name()), tag);
    }

    static InputStream open(StorageProvider provider, DavPath path, Info info, long offset, long length) {
        if (length == 0) return InputStream.nullInputStream();
        if (info.tag != null)
            return provider.openVersion(path.key(), offset, length, info.tag.substring(1, info.tag.length()-1));
        return offset == 0 && length == info.size ? provider.openSequential(path.key(), length)
                : provider.open(path.key(), offset, length);
    }

    private static boolean match(String header, Info info, boolean weak) {
        if (info == null) return false;
        for (String part : header.split(",")) {
            String value = part.trim();
            if (value.equals("*") || value.equals(info.tag)
                    || weak && info.tag != null && value.equals("W/" + info.tag)) return true;
        }
        return false;
    }

    private static long date(HttpServletRequest req, String key) {
        try { return req.getDateHeader(key); }
        catch (IllegalArgumentException e) { return -1; }
    }

    static boolean conditions(HttpServletRequest req, Info info, boolean read) {
        String match = req.getHeader("If-Match"), none = req.getHeader("If-None-Match");
        long time = info == null || info.modified == null ? -1 : info.modified / 1000 * 1000;
        long until = date(req, "If-Unmodified-Since");
        if (match != null ? !match(match, info, false) : until >= 0 && time > until) throw new Failure(412);
        if (none != null ? match(none, info, true) : read && time >= 0 && date(req,"If-Modified-Since") >= time) {
            if (read) return false;
            throw new Failure(412);
        }
        return true;
    }

    static void send(HttpServletRequest req, HttpServletResponse res, Info info, StorageProvider provider,
                     DavPath path) throws IOException {
        if (info.tag != null) res.setHeader("ETag", info.tag);
        if (info.modified != null) res.setHeader("Last-Modified", info.date());
        res.setHeader("Accept-Ranges","bytes");
        if (!conditions(req,info,true)) {
            res.setStatus(304);
            return;
        }
        long offset = 0, length = info.size;
        String range = req.getHeader("Range"), validator = req.getHeader("If-Range");
        boolean head = req.getMethod().equals("HEAD");
        if (!head && range != null && range.startsWith("bytes=") && !range.contains(",")
                && (validator == null || validator.equals(info.tag)
                || info.modified != null && validator.equals(info.date()))) {
            try {
                var selected = HttpRange.parseRanges(range).getFirst();
                offset = selected.getRangeStart(info.size);
                long end = selected.getRangeEnd(info.size);
                if (offset < 0 || end < offset || offset >= info.size) throw new IllegalArgumentException();
                length = end - offset + 1;
                res.setStatus(206);
                res.setHeader("Content-Range","bytes " + offset + "-" + end + "/" + info.size);
            } catch (IllegalArgumentException | NoSuchElementException e) {
                res.setHeader("Content-Range","bytes */" + info.size);
                throw new Failure(416);
            }
        }
        res.setContentType(info.type);
        res.setContentLengthLong(length);
        if (head || length == 0) return;
        // DAV never returns an object-store redirect, even with redirect=manual.
        try (var in = open(provider,path,info,offset,length)) {
            if (in.transferTo(res.getOutputStream()) != length) throw new EOFException("Incomplete DAV response");
        }
    }
}
