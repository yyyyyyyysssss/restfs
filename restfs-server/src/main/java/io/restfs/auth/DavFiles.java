package io.restfs.auth;

import io.restfs.storage.*;
import io.restfs.storage.StorageBrowser.*;
import io.restfs.support.RequestLog;
import jakarta.servlet.http.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

import static io.restfs.auth.WebDavServlet.*;

final class DavFiles {
    private static final Semaphore UPLOADS = new Semaphore(16);
    private final StorageProvider provider;
    private final PhysicalFiles files;
    private final DirectoryUpload staging;
    private final DavPath source;
    private final HttpServletRequest req;
    private final HttpServletResponse res;
    private final Map<String,Integer> failures = new LinkedHashMap<>();

    DavFiles(StorageProvider provider, PhysicalFiles files, DirectoryUpload staging, DavPath source,
             HttpServletRequest req, HttpServletResponse res) {
        this.provider = provider;
        this.files = files;
        this.staging = staging;
        this.source = source;
        this.req = req;
        this.res = res;
    }

    private boolean emptyRoot;

    void ensureRoot(String method) {
        var root = new DavPath(source.base(), source.location(), source.prefix());
        var item = lookup(root);
        if (item != null) {
            if (!item.directory()) throw new Failure(409);
            return;
        }
        if (method.equals("PUT") || method.equals("MKCOL")) {
            try { mkdir(root); }
            catch (RuntimeException ex) {
                var current = lookup(root);
                if (current == null || !current.directory()) throw ex;
            }
        } else emptyRoot = true;
    }

    void list(DavPath folder, boolean fresh, Consumer<Item> consume) {
        if (emptyRoot && folder.root()) return;
        String cursor = null;
        do {
            var page = provider.browse(folder.bucket(), folder.physical(), cursor, 256, fresh && cursor == null);
            page.items().forEach(consume);
            if (cursor != null && cursor.equals(page.next())) throw new Failure(502);
            cursor = page.next();
        } while (cursor != null);
    }

    private DavPath parent(DavPath p) { return new DavPath(p.base(), p.location(), p.parent(), p.prefix()); }

    private Item lookup(DavPath p) {
        if (p.root()) return new Item(p.name(), true, 0);
        Item[] found = new Item[1];
        list(parent(p), true, item -> {
            if (item.name().equals(p.name())) {
                if (found[0] != null) throw new Failure(409);
                found[0] = item;
            }
        });
        return found[0];
    }

    private void requireParent(DavPath p) {
        var dir = lookup(parent(p));
        if (dir == null || !dir.directory()) throw new Failure(409);
    }

    private Item existing;
    Item existing() {
        if (existing == null) existing = lookup(source);
        if (existing == null) throw new Failure(404);
        if (!existing.directory() && req.getRequestURI().endsWith("/")) throw new Failure(404);
        return existing;
    }

    DavRead.Info infoRequired() { return DavRead.describe(provider,source,existing()); }

    String allow(User user) {
        boolean dir = existing().directory();
        String base = "OPTIONS, PROPFIND" + (dir ? "" : ", GET, HEAD");
        if (!user.write()) return base;
        base += ", PROPPATCH";
        for (String method : List.of("DELETE","COPY","MOVE"))
            if (user.policy().permits(method)) base += ", " + method;
        return dir || user.policy().denyOverwrite() ? base : base + ", PUT";
    }

    void write(User user, DavPath to) throws IOException {
        var targets = to == null ? List.of(source.target()) : List.of(source.target(), to.target());
        try {
            int status = files.exclusive(targets, () -> {
                try { return change(user, to); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            });
            if (failures.isEmpty()) res.setStatus(status);
            else DavProperties.errors(res, failures);
        } catch (UncheckedIOException e) { throw e.getCause(); }
    }

    private int change(User user, DavPath to) throws IOException {
        String method = req.getMethod();
        if (method.equals("PUT") || method.equals("MKCOL")) requireParent(source);
        Item item = lookup(source);
        var info = DavRead.describe(provider, source, item);
        DavRead.conditions(req, info, false);
        if (method.equals("PUT")) {
            if (req.getRequestURI().endsWith("/") || item != null && item.directory()) throw new Failure(409);
            if (item != null && user.policy().denyOverwrite()) throw putFailure(403,"dav_overwrite");
            put(user.limit(), info);
            return item == null ? 201 : 204;
        }
        if (method.equals("MKCOL")) {
            if (item != null) {
                res.setHeader("Allow",allow(user));
                throw new Failure(405);
            }
            if (req.getInputStream().read() != -1) throw new Failure(415);
            mkdir(source);
            return 201;
        }
        if (item == null || !item.directory() && req.getRequestURI().endsWith("/")) throw new Failure(404);
        String depth = Objects.requireNonNullElse(req.getHeader("Depth"), "infinity");
        if (item.directory() && !depth.equalsIgnoreCase("infinity") && !(method.equals("COPY") && depth.equals("0")))
            throw new Failure(400);
        if (method.equals("DELETE")) {
            if (item.directory()) removeTree(snapshot(source, item, true));
            else provider.delete(source.key());
            return 204;
        }

        String overwrite = Objects.requireNonNullElse(req.getHeader("Overwrite"), "T");
        if (!Set.of("T","F").contains(overwrite)) throw new Failure(400);
        requireParent(to);
        Item target = lookup(to);
        if (target != null && user.policy().denyOverwrite()) throw putFailure(403,"dav_overwrite");
        if (target != null && overwrite.equals("F")) throw new Failure(412);
        if (target != null && target.directory() != item.directory()) throw new Failure(409);
        boolean move = method.equals("MOVE");
        if (move && target == null && provider.type() != StorageType.S3) {
            var rename = new Change(Action.RENAME,source.bucket(),source.physicalParent(),source.name(),item.directory(),to.name());
            provider.moveExternal(rename, to.physicalParent());
        } else {
            transfer(to, item, target, move, !depth.equals("0"));
        }
        return target == null ? 201 : 204;
    }

    private static Failure putFailure(int status, String reason) {
        RequestLog.reason(reason);
        return new Failure(status);
    }

    // Ranged PUT is a byte update, not a blind append. Preserve both sides on retries.
    private record WriteRange(long start, long end, long suffix) {
        private static final java.util.regex.Pattern BYTES = java.util.regex.Pattern.compile(
                "bytes +([0-9]+)-([0-9]+)/([0-9]+|[*])", java.util.regex.Pattern.CASE_INSENSITIVE);

        static WriteRange parse(HttpServletRequest request, long previous, long limit) {
            var values = request.getHeaders("Content-Range");
            if (!values.hasMoreElements()) return null;
            var match = BYTES.matcher(values.nextElement());
            if (values.hasMoreElements() || !match.matches()) throw putFailure(400, "invalid_content_range");
            try {
                long first = Long.parseLong(match.group(1));
                long last = Long.parseLong(match.group(2));
                long size = match.group(3).equals("*") ? -1 : Long.parseLong(match.group(3));
                if (first > last || size >= 0 && last >= size) throw putFailure(400, "invalid_range_bounds");
                if (last >= limit || size > limit) throw putFailure(413, "range_too_large");
                long end = last + 1;
                long length = request.getContentLengthLong();
                if (length >= 0 && length != end - first) throw putFailure(400, "range_length_mismatch");
                if (first > previous) throw putFailure(409, "range_gap");
                // Only an explicitly complete representation can shorten an existing file.
                boolean complete = first == 0 && end == size;
                if (!complete && previous > limit) throw putFailure(413, "range_too_large");
                return new WriteRange(first, end, complete ? 0 : Math.max(0, previous - end));
            } catch (NumberFormatException ex) {
                throw putFailure(400, "invalid_content_range");
            }
        }
    }

    private void copyExisting(DavRead.Info before, long offset, long length, OutputStream out) throws IOException {
        if (length == 0) return;
        try (var in = DavRead.open(provider, source, before, offset, length)) {
            if (in.transferTo(out) != length) throw putFailure(502, "incomplete_range_source");
        }
    }

    private void put(long limit, DavRead.Info before) throws IOException {
        long expected = req.getContentLengthLong();
        if (expected > limit) throw new Failure(413);
        var range = WriteRange.parse(req, before == null ? 0 : before.size(), limit);
        if (range != null) expected = range.end - range.start;
        if (range != null) io.restfs.support.Traffic.diskCheck(range.end + range.suffix);
        if (!UPLOADS.tryAcquire()) throw new Failure(503);
        Path temp = null;
        try {
            temp = staging.beginDavUpload();
            long total = 0;
            try (var out = Files.newOutputStream(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                if (range != null) copyExisting(before, 0, range.start, out);
                var data = req.getInputStream();
                byte[] buffer = new byte[65536];
                for (int n; (n = data.read(buffer)) != -1;) {
                    if (range != null && n > expected - total) throw putFailure(400, "range_length_mismatch");
                    if (n > limit - total) throw new Failure(413);
                    out.write(buffer, 0, n);
                    total += n;
                }
                if (expected >= 0 && total != expected) throw putFailure(400, "put_length_mismatch");
                if (range != null) {
                    copyExisting(before, range.end, range.suffix, out);
                    total = range.end + range.suffix;
                }
            }
            var current = DavRead.describe(provider,source,lookup(source));
            DavRead.conditions(req,current,false);
            if (!Objects.equals(before,current)) throw new Failure(409);
            if (!provider.createStagedFile(source.destination(before != null),temp,total,DavRead.type(source.name())))
                throw new Failure(req.getHeader("If-None-Match") != null ? 412 : 409);
        } catch (FileSystemException e) {
            throw new Failure(507);
        } finally {
            UPLOADS.release();
            if (temp != null) staging.endDavUpload(temp);
        }
    }

    private void mkdir(DavPath path) {
        provider.change(new Change(Action.MKDIR,path.bucket(),path.physicalParent(),path.name(),true,null));
    }

    private void rename(DavPath path, String name, boolean directory) {
        provider.change(new Change(Action.RENAME,path.bucket(),path.physicalParent(),path.name(),directory,name));
    }

    // Breadth-first inventory: never delete while paginating, never follow entries added later.
    private LinkedHashMap<DavPath,Item> snapshot(DavPath root, Item item, boolean recursive) {
        if (item == null) throw new Failure(409);
        var result = new LinkedHashMap<DavPath,Item>();
        result.put(root,item);
        if (!recursive || !item.directory()) return result;
        var pending = new ArrayDeque<DavPath>();
        pending.add(root);
        while (!pending.isEmpty()) {
            var dir = pending.remove();
            list(dir, true, child -> {
                if (result.size() >= 100_000) throw new Failure(507);
                var path = dir.child(child.name());
                if (result.put(path,child) != null) throw new Failure(409);
                if (child.directory()) pending.add(path);
            });
        }
        return result;
    }

    private void removeTree(LinkedHashMap<DavPath,Item> tree) {
        var blocked = new HashSet<DavPath>();
        // Siblings are adjacent in the breadth-first inventory. Re-list once per parent,
        // not once per file, and delete only entries matching the original inventory.
        DavPath checked = null;
        var current = new HashMap<String,Item>();
        for (var entry : tree.reversed().entrySet()) {
            var path = entry.getKey();
            var item = entry.getValue();
            if (blocked.contains(path)) {
                blocked.add(parent(path));
                continue;
            }
            try {
                if (item.directory()) {
                    if (provider.type() == StorageType.S3 && lookup(path) == null) continue;
                    if (provider.type() == StorageType.WEBDAV) {
                        provider.deleteDavCollection(path.bucket(),path.physical());
                    } else provider.change(new Change(Action.RMDIR,path.bucket(),path.physicalParent(),path.name(),true,null));
                } else {
                    var dir = parent(path);
                    if (!dir.equals(checked)) {
                        current.clear();
                        list(dir,true,child -> {
                            if (current.put(child.name(),child) != null) throw new Failure(409);
                        });
                        checked = dir;
                    }
                    if (!item.equals(current.get(path.name()))) throw new Failure(409);
                    provider.delete(path.key());
                }
            } catch (RuntimeException e) {
                failures.put(path.href(item.directory()), status(e));
                blocked.add(parent(path));
            }
        }
    }

    // Only clean up paths created by this transfer, never recursively delete an
    // unverified staging directory after a partial copy or a failed swap.
    private void discardStaging(LinkedHashMap<DavPath,Item> created) {
        if (created.isEmpty()) return;
        try { removeTree(created); }
        catch (RuntimeException ex) { failures.put(created.firstEntry().getKey().href(true),status(ex)); }
    }

    private void transfer(DavPath to, Item item, Item target, boolean move, boolean deep) {
        var tree = snapshot(source,item,deep);
        boolean swap = item.directory() && target != null;
        if (swap && provider.type() == StorageType.S3) throw new Failure(409);
        var dest = swap ? parent(to).child(".dav-" + UUID.randomUUID()) : to;
        var created = new LinkedHashMap<DavPath,Item>();
        var previous = swap ? snapshot(to,target,true) : null;
        var versions = new HashMap<DavPath,DavRead.Info>();
        for (var entry : tree.entrySet()) {
            DavPath from = entry.getKey();
            DavPath next = new DavPath(to.base(),to.location(),dest.path() + from.path().substring(source.path().length()),to.prefix());
            try {
                StorageBrowser.validate(next.physical());
                if (entry.getValue().directory()) {
                    mkdir(next);
                    if (swap) created.put(next, new Item(next.name(),true,0));
                }
                else {
                    var info = DavRead.describe(provider,from,entry.getValue());
                    io.restfs.support.Traffic.diskCheck(info.size());
                    versions.put(from,info);
                    try (var data = DavRead.open(provider,from,info,0,info.size())) {
                        if (!provider.createFile(next.destination(target != null && from.equals(source)),data,info.size(),info.type()))
                            throw new Failure(412);
                    }
                    if (provider.stat(next.key()).orElseThrow(() -> new Failure(502)).size() != info.size())
                        throw new Failure(502);
                    if (swap) {
                        var published = lookup(next);
                        if (published == null || published.directory() || published.size() != info.size())
                            throw new Failure(409);
                        created.put(next,published);
                    }
                }
            } catch (IOException | RuntimeException e) {
                int error = e instanceof RuntimeException r ? status(r) : 502;
                if (!item.directory()) throw new Failure(error);
                failures.put(from.href(entry.getValue().directory()),error);
                discardStaging(created);
                return;
            }
        }
        if (swap) {
            var backup = parent(to).child(".dav-" + UUID.randomUUID());
            try {
                if (!previous.equals(snapshot(to,lookup(to),true))) throw new Failure(409);
                rename(to,backup.name(),true);
            } catch (RuntimeException ex) {
                discardStaging(created);
                throw ex;
            }
            try { rename(dest,to.name(),true); }
            catch (RuntimeException ex) {
                rename(backup,to.name(),true);
                discardStaging(created);
                throw ex;
            }
            var retired = new LinkedHashMap<DavPath,Item>();
            previous.forEach((old, value) -> retired.put(new DavPath(backup.base(), backup.location(),
                    backup.path() + old.path().substring(to.path().length()),backup.prefix()), value));
            removeTree(retired);
            if (!failures.isEmpty()) return;
        }
        if (move) {
            if (!tree.equals(snapshot(source,lookup(source),true))) throw new Failure(409);
            versions.forEach((key,info) -> {
                if (!info.equals(DavRead.describe(provider,key,tree.get(key)))) throw new Failure(409);
            });
            if (item.directory()) removeTree(tree);
            else provider.delete(source.key());
        }
    }
}
