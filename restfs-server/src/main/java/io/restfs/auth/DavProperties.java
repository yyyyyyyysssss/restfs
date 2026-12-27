package io.restfs.auth;

import io.restfs.support.RequestLog;
import jakarta.servlet.http.*;
import org.w3c.dom.*;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import javax.xml.parsers.*;
import javax.xml.stream.*;
import java.io.*;
import java.util.*;

import static io.restfs.auth.WebDavServlet.Failure;

final class DavProperties {
    private static final String DAV = "DAV:";
    private static final int MAX_XML = 65536;
    private static final Set<String> PROTECTED = Set.of("displayname", "resourcetype", "getcontentlength",
            "getcontenttype", "getlastmodified", "getetag", "creationdate", "supportedlock", "lockdiscovery");
    private static QName name(Element e) { return new QName(e.getNamespaceURI(), e.getLocalName()); }
    private static boolean is(Element e, String local) { return name(e).equals(new QName(DAV, local)); }
    private static List<Element> children(Element parent) {
        var result = new ArrayList<Element>();
        for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element e) result.add(e);
        return result;
    }

    private static Element parse(HttpServletRequest req, String expected) throws IOException {
        byte[] body = req.getInputStream().readNBytes(MAX_XML + 1);
        if (body.length > MAX_XML) throw new Failure(413);
        if (body.length == 0 && expected.equals("propfind")) return null;
        if (body.length == 0) throw new Failure(400);
        try {
            var f = DocumentBuilderFactory.newDefaultNSInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setAttribute("jdk.xml.maxElementDepth", "32");
            var builder = f.newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
            var root = builder.parse(new ByteArrayInputStream(body)).getDocumentElement();
            if (!is(root, expected)) throw new Failure(400);
            if (root.getElementsByTagName("*").getLength() > 512) throw new Failure(413);
            return root;
        } catch (SAXException ex) { throw new Failure(400); }
        catch (ParserConfigurationException ex) { throw new IllegalStateException(ex); }
    }

    static void find(HttpServletRequest req, HttpServletResponse res, DavPath path, DavFiles files,
                     WebDavServlet.User user) throws IOException {
        String depth = Objects.requireNonNullElse(req.getHeader("Depth"), "infinity");
        if ("infinity".equalsIgnoreCase(depth)) {
            res.setStatus(403);
            res.setContentType("application/xml;charset=UTF-8");
            res.getWriter().write("<D:error xmlns:D=\"DAV:\"><D:propfind-finite-depth/></D:error>");
            return;
        }
        if (!Set.of("0","1").contains(depth)) throw new Failure(400);
        var root = parse(req, "propfind");
        boolean names = false, all = root == null;
        Set<QName> requested = new LinkedHashSet<>();
        if (root != null) {
            int modes = 0;
            boolean include = false;
            for (var child : children(root)) {
                if (is(child,"allprop")) { all = true; modes++; }
                else if (is(child,"propname")) { names = true; modes++; }
                else if (is(child,"prop") || is(child,"include")) {
                    if (is(child,"include")) include = true;
                    else modes++;
                    for (var prop : children(child)) requested.add(name(prop));
                }
            }
            if (modes != 1 || include && !all) throw new Failure(400);
        }
        var self = files == null ? DavRead.Info.directory() : files.infoRequired();
        var out = new DavProperties(res, names, all, requested);
        out.entry(path, self);
        if (depth.equals("1") && self.collection()) {
            if (files == null) {
                for (var space : user.spaces())
                    out.entry(new DavPath(path.base(), space, ""), DavRead.Info.directory());
            } else {
                files.list(path, false, item -> {
                    try {
                        var child = path.child(item.name());
                        out.entry(child, DavRead.listed(item));
                    } catch (io.restfs.api.ApiException invalid) {
                        // Skip entries outside the physical browser's addressable namespace.
                    }
                });
            }
        }
        out.finish();
    }

    static void patch(HttpServletRequest req, HttpServletResponse res, DavPath path, boolean directory) throws IOException {
        var root = parse(req, "propertyupdate");
        List<QName> protectedNames = new ArrayList<>(), denied = new ArrayList<>(), removed = new ArrayList<>();
        for (var op : children(root)) {
            boolean remove = is(op,"remove");
            var elements = children(op);
            if ((!remove && !is(op,"set")) || elements.size() != 1 || !is(elements.getFirst(),"prop"))
                throw new Failure(400);
            var props = children(elements.getFirst());
            if (props.isEmpty()) throw new Failure(400);
            for (var prop : props) {
                if (remove && prop.hasChildNodes()) throw new Failure(400);
                var key = name(prop);
                if (DAV.equals(key.getNamespaceURI()) && PROTECTED.contains(key.getLocalPart()))
                    protectedNames.add(key);
                else if (remove) removed.add(key);
                else denied.add(key);
            }
        }
        boolean failed = !denied.isEmpty() || !protectedNames.isEmpty();
        if (failed) RequestLog.partial(denied.size() + protectedNames.size() + removed.size());
        if (!failed && removed.isEmpty()) throw new Failure(400);
        var out = new DavProperties(res, true, false, Set.of());
        out.begin(path.href(directory));
        out.group(protectedNames, Map.of(), 403, true);
        out.group(denied, Map.of(), 403, false);
        out.group(removed, Map.of(), failed ? 424 : 200, false);
        out.end();
        out.finish();
    }

    private final XMLStreamWriter xml;
    private final boolean names, all;
    private final Set<QName> requested;
    private DavProperties(HttpServletResponse res, boolean names, boolean all, Set<QName> requested) throws IOException {
        this.names = names;
        this.all = all;
        this.requested = requested;
        res.setStatus(207);
        res.setContentType("application/xml;charset=UTF-8");
        try {
            xml = XMLOutputFactory.newDefaultFactory().createXMLStreamWriter(res.getOutputStream(),"UTF-8");
            xml.writeStartDocument("UTF-8","1.0");
            start("multistatus");
            xml.writeNamespace("D", DAV);
        } catch (XMLStreamException e) { throw new IOException(e); }
    }

    private void entry(DavPath path, DavRead.Info info) {
        var values = new LinkedHashMap<QName,String>();
        values.put(new QName(DAV,"displayname"), path.name());
        values.put(new QName(DAV,"resourcetype"), info.collection() ? "collection" : "");
        if (!info.collection()) {
            if (info.size() >= 0) values.put(new QName(DAV,"getcontentlength"), Long.toString(info.size()));
            values.put(new QName(DAV,"getcontenttype"), info.type());
        }
        if (info.modified() != null) values.put(new QName(DAV,"getlastmodified"), info.date());
        if (info.tag() != null) values.put(new QName(DAV,"getetag"), info.tag());
        var found = new LinkedHashSet<>(values.keySet());
        if (!all && !names) found.retainAll(requested);
        var missing = new LinkedHashSet<>(requested);
        missing.removeAll(found);
        begin(path.href(info.collection()));
        group(found, values, 200, false);
        group(missing, values, 404, false);
        end();
    }

    private void group(Collection<QName> keys, Map<QName,String> values, int status, boolean protectedProperty) {
        if (keys.isEmpty()) return;
        start("propstat");
        start("prop");
        for (QName key : keys) {
            String ns = key.getNamespaceURI();
            try {
                if (DAV.equals(ns)) start(key.getLocalPart());
                else if (ns.isEmpty()) xml.writeStartElement(key.getLocalPart());
                else if (XMLConstants.XML_NS_URI.equals(ns)) xml.writeStartElement("xml",key.getLocalPart(),ns);
                else {
                    xml.writeStartElement("P",key.getLocalPart(),ns);
                    xml.writeNamespace("P",ns);
                }
                if (!names && status == 200) {
                    String value = values.get(key);
                    if (key.getLocalPart().equals("resourcetype") && !value.isEmpty()) {
                        start("collection");
                        end();
                    } else xml.writeCharacters(value);
                }
                end();
            } catch (XMLStreamException e) { throw new IllegalStateException(e); }
        }
        end();
        status(status);
        if (protectedProperty) {
            start("error");
            start("cannot-modify-protected-property");
            end();
            end();
        }
        end();
    }

    static void errors(HttpServletResponse res, Map<String,Integer> failures) throws IOException {
        var out = new DavProperties(res, false, false, Set.of());
        RequestLog.partial(failures.size());
        failures.forEach((href, status) -> {
            out.begin(href);
            out.status(status);
            out.end();
        });
        out.finish();
    }

    private void begin(String href) {
        start("response");
        text("href", href);
    }
    private void status(int code) {
        var value = org.springframework.http.HttpStatus.resolve(code);
        text("status", "HTTP/1.1 " + code + " " + (value == null ? "Error" : value.getReasonPhrase()));
    }
    private void start(String local) {
        try { xml.writeStartElement("D",local,DAV); }
        catch (XMLStreamException e) { throw new IllegalStateException(e); }
    }
    private void text(String local, String value) {
        start(local);
        try { xml.writeCharacters(value); }
        catch (XMLStreamException e) { throw new IllegalStateException(e); }
        end();
    }
    private void end() {
        try { xml.writeEndElement(); }
        catch (XMLStreamException e) { throw new IllegalStateException(e); }
    }
    private void finish() throws IOException {
        end();
        try { xml.writeEndDocument(); xml.flush(); }
        catch (XMLStreamException e) { throw new IOException(e); }
    }
}
