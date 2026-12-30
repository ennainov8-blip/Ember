package com.example.ember;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

final class DashManifest {
    private static final Pattern DURATION = Pattern.compile(
            "^P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+(?:\\.\\d+)?)S)?)?$");
    private static final Pattern TEMPLATE_VAR = Pattern.compile(
            "\\$(RepresentationID|Number|Time|Bandwidth)(?:%0(\\d+)d)?\\$");
    private static final int MAX_SEGMENTS = 100000;

    static final class Segment {
        final String url;
        final String range;

        Segment(String url, String range) {
            this.url = url;
            this.range = range == null ? "" : range;
        }
    }

    static final class Representation {
        final String id;
        final String mimeType;
        final String codecs;
        final int width;
        final int height;
        final long bandwidth;
        final Segment initialization;
        final List<Segment> segments;

        Representation(String id, String mimeType, String codecs, int width, int height,
                       long bandwidth, Segment initialization, List<Segment> segments) {
            this.id = id == null ? "" : id;
            this.mimeType = mimeType == null ? "" : mimeType;
            this.codecs = codecs == null ? "" : codecs;
            this.width = width;
            this.height = height;
            this.bandwidth = bandwidth;
            this.initialization = initialization;
            this.segments = segments;
        }

        String label() {
            StringBuilder out = new StringBuilder();
            if (height > 0) out.append(height).append("p");
            else if (mimeType.startsWith("audio/")) out.append("Audio");
            else out.append("Stream");
            if (bandwidth > 0) {
                double mbps = bandwidth / 1_000_000.0;
                out.append(" • ");
                if (mbps >= 1.0) out.append(String.format(Locale.ROOT, "%.1f Mbps", mbps));
                else out.append(bandwidth / 1000).append(" kbps");
            }
            return out.toString();
        }

        boolean isMp4() {
            String mime = mimeType.toLowerCase(Locale.ROOT);
            String codec = codecs.toLowerCase(Locale.ROOT);
            return mime.contains("mp4") || codec.startsWith("avc1") || codec.startsWith("avc3")
                    || codec.startsWith("hev1") || codec.startsWith("hvc1")
                    || codec.startsWith("mp4a") || codec.startsWith("ac-3")
                    || codec.startsWith("ec-3");
        }
    }

    static final class Selection {
        final Representation video;
        final Representation audio;

        Selection(Representation video, Representation audio) {
            this.video = video;
            this.audio = audio;
        }
    }

    static final class Manifest {
        final List<Representation> videos;
        final List<Representation> audios;
        final boolean encrypted;
        final boolean dynamic;

        Manifest(List<Representation> videos, List<Representation> audios,
                 boolean encrypted, boolean dynamic) {
            this.videos = videos;
            this.audios = audios;
            this.encrypted = encrypted;
            this.dynamic = dynamic;
        }

        Selection select(String videoId) throws IOException {
            if (dynamic) throw new IOException("DASH live belum didukung");
            if (encrypted) throw new IOException("DASH ber-DRM tidak didukung");
            Representation video = null;
            if (!videos.isEmpty()) {
                if (videoId != null && !videoId.isEmpty()) {
                    for (Representation candidate : videos) {
                        if (candidate.id.equals(videoId)) {
                            video = candidate;
                            break;
                        }
                    }
                    if (video == null) throw new IOException("Kualitas DASH tidak ditemukan");
                } else {
                    for (Representation candidate : videos) {
                        if (candidate.isMp4()) {
                            video = candidate;
                            break;
                        }
                    }
                    if (video == null) video = videos.get(0);
                }
            }
            Representation audio = null;
            for (Representation candidate : audios) {
                if (candidate.isMp4()) {
                    audio = candidate;
                    break;
                }
            }
            if (audio == null && !audios.isEmpty()) audio = audios.get(0);
            if (video == null && audio == null) {
                throw new IOException("Manifest tidak berisi video atau audio");
            }
            return new Selection(video, audio);
        }
    }

    private static final class TimelineEntry {
        long time = -1;
        long duration;
        int repeat;
    }

    private static final class Initialization {
        String source = "";
        String range = "";
    }

    private static final class Template {
        String media = "";
        String initialization = "";
        long timescale = 1;
        long duration;
        long startNumber = 1;
        long presentationTimeOffset;
        Initialization init;
        final List<TimelineEntry> timeline = new ArrayList<>();
    }

    private static final class SegmentUrl {
        String media = "";
        String range = "";
    }

    private static final class SegmentList {
        Initialization init;
        final List<SegmentUrl> urls = new ArrayList<>();
    }

    private DashManifest() {
    }

    static Manifest parse(String xml, String manifestUrl) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            feature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
            feature(factory, "http://xml.org/sax/features/external-general-entities", false);
            feature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
            feature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            attribute(factory, "http://javax.xml.XMLConstants/property/accessExternalDTD", "");
            attribute(factory, "http://javax.xml.XMLConstants/property/accessExternalSchema", "");
            Document document = factory.newDocumentBuilder().parse(
                    new InputSource(new StringReader(xml)));
            Element root = document.getDocumentElement();
            if (!"MPD".equals(local(root))) throw new IOException("Respons bukan manifest DASH");

            boolean dynamic = "dynamic".equalsIgnoreCase(attr(root, "type", "static"));
            boolean encrypted = containsElement(root, "ContentProtection");
            double manifestDuration = duration(attr(root, "mediaPresentationDuration", ""));
            List<Element> periods = children(root, "Period");
            if (periods.isEmpty()) throw new IOException("Manifest DASH tidak berisi Period");
            if (periods.size() > 1) throw new IOException("DASH multi-Period belum didukung");

            Element period = periods.get(0);
            double periodDuration = duration(attr(period, "duration", ""));
            if (periodDuration <= 0) periodDuration = manifestDuration;
            String rootBase = resolve(manifestUrl, text(child(root, "BaseURL")));
            String periodBase = resolve(rootBase, text(child(period, "BaseURL")));
            List<Representation> videos = new ArrayList<>();
            List<Representation> audios = new ArrayList<>();

            for (Element adaptation : children(period, "AdaptationSet")) {
                String adaptationBaseText = text(child(adaptation, "BaseURL"));
                String adaptationBase = resolve(periodBase, adaptationBaseText);
                String adaptationType = attr(adaptation, "contentType", "");
                String adaptationMime = attr(adaptation, "mimeType", "");
                String adaptationCodecs = attr(adaptation, "codecs", "");
                int adaptationWidth = integer(attr(adaptation, "width", ""), 0);
                int adaptationHeight = integer(attr(adaptation, "height", ""), 0);
                Template adaptationTemplate = template(child(adaptation, "SegmentTemplate"), null);
                SegmentList adaptationList = segmentList(child(adaptation, "SegmentList"), null);

                for (Element item : children(adaptation, "Representation")) {
                    String mime = attr(item, "mimeType", adaptationMime);
                    String codecs = attr(item, "codecs", adaptationCodecs);
                    String contentType = attr(item, "contentType", adaptationType);
                    if (contentType.isEmpty()) {
                        if (mime.startsWith("video/")) contentType = "video";
                        else if (mime.startsWith("audio/")) contentType = "audio";
                    }
                    if (!"video".equals(contentType) && !"audio".equals(contentType)) continue;

                    String itemBaseText = text(child(item, "BaseURL"));
                    String base = resolve(adaptationBase, itemBaseText);
                    Element templateElement = child(item, "SegmentTemplate");
                    Element listElement = child(item, "SegmentList");
                    Template template = null;
                    SegmentList list = null;
                    if (templateElement != null) {
                        template = template(templateElement, adaptationTemplate);
                    } else if (listElement != null) {
                        list = segmentList(listElement, adaptationList);
                    } else {
                        template = adaptationTemplate;
                        list = adaptationList;
                    }
                    String id = attr(item, "id", "");
                    long bandwidth = longNumber(attr(item, "bandwidth", ""), 0);
                    int width = integer(attr(item, "width", ""), adaptationWidth);
                    int height = integer(attr(item, "height", ""), adaptationHeight);
                    List<Segment> segments = new ArrayList<>();
                    Segment initialization = null;

                    if (template != null && !template.media.isEmpty()) {
                        initialization = initialization(template.init, template.initialization,
                                base, id, bandwidth, 0, 0);
                        fillTemplateSegments(template, base, id, bandwidth,
                                periodDuration, segments);
                    } else if (list != null && !list.urls.isEmpty()) {
                        initialization = initialization(list.init, "", base, id,
                                bandwidth, 0, 0);
                        for (SegmentUrl url : list.urls) {
                            if (url.media.isEmpty() && url.range.isEmpty()) continue;
                            String mediaUrl = url.media.isEmpty() ? base : resolve(base, url.media);
                            segments.add(new Segment(mediaUrl, range(url.range)));
                        }
                    } else if (!itemBaseText.isEmpty() || !adaptationBaseText.isEmpty()) {
                        segments.add(new Segment(base, ""));
                    }

                    if (segments.isEmpty()) continue;
                    Representation representation = new Representation(id, mime, codecs,
                            width, height, bandwidth, initialization, segments);
                    if ("video".equals(contentType)) videos.add(representation);
                    else audios.add(representation);
                }
            }

            videos.sort((a, b) -> {
                if (a.height != b.height) return Integer.compare(b.height, a.height);
                return Long.compare(b.bandwidth, a.bandwidth);
            });
            audios.sort((a, b) -> Long.compare(b.bandwidth, a.bandwidth));
            if (videos.isEmpty() && audios.isEmpty()) {
                throw new IOException("Manifest tidak berisi segmen video atau audio");
            }
            return new Manifest(Collections.unmodifiableList(videos),
                    Collections.unmodifiableList(audios), encrypted, dynamic);
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Manifest DASH tidak valid", error);
        }
    }

    private static void fillTemplateSegments(Template template, String base, String id,
                                             long bandwidth, double periodDuration,
                                             List<Segment> out) throws IOException {
        long timescale = Math.max(1, template.timescale);
        long number = Math.max(0, template.startNumber);
        if (!template.timeline.isEmpty()) {
            long time = 0;
            long end = periodDuration > 0
                    ? (long) Math.ceil(periodDuration * timescale) : Long.MAX_VALUE;
            for (TimelineEntry entry : template.timeline) {
                if (entry.duration <= 0) continue;
                if (entry.time >= 0) time = entry.time;
                long count;
                if (entry.repeat < 0) {
                    if (end == Long.MAX_VALUE) {
                        throw new IOException("Durasi SegmentTimeline tidak diketahui");
                    }
                    count = Math.max(0, (end - time + entry.duration - 1) / entry.duration);
                } else {
                    count = (long) entry.repeat + 1;
                }
                for (long i = 0; i < count; i++) {
                    addTemplateSegment(template, base, id, bandwidth, number++, time, out);
                    time += entry.duration;
                }
            }
            return;
        }
        if (template.duration <= 0 || periodDuration <= 0) {
            throw new IOException("Durasi segmen DASH tidak diketahui");
        }
        long count = (long) Math.ceil(periodDuration * timescale / template.duration);
        for (long i = 0; i < count; i++) {
            long time = i * template.duration;
            addTemplateSegment(template, base, id, bandwidth, number++, time, out);
        }
    }

    private static void addTemplateSegment(Template template, String base, String id,
                                           long bandwidth, long number, long time,
                                           List<Segment> out) throws IOException {
        if (out.size() >= MAX_SEGMENTS) throw new IOException("Terlalu banyak segmen DASH");
        String media = substitute(template.media, id, bandwidth, number, time);
        out.add(new Segment(resolve(base, media), ""));
    }

    private static Segment initialization(Initialization init, String fallback, String base,
                                          String id, long bandwidth, long number, long time)
            throws IOException {
        String source = init != null && !init.source.isEmpty() ? init.source : fallback;
        if ((source == null || source.isEmpty()) && init != null && !init.range.isEmpty()) {
            return new Segment(base, range(init.range));
        }
        if (source == null || source.isEmpty()) return null;
        String url = resolve(base, substitute(source, id, bandwidth, number, time));
        return new Segment(url, init == null ? "" : range(init.range));
    }

    private static Template template(Element element, Template parent) {
        if (element == null) return parent;
        Template out = new Template();
        if (parent != null) {
            out.media = parent.media;
            out.initialization = parent.initialization;
            out.timescale = parent.timescale;
            out.duration = parent.duration;
            out.startNumber = parent.startNumber;
            out.presentationTimeOffset = parent.presentationTimeOffset;
            out.init = parent.init;
            out.timeline.addAll(parent.timeline);
        }
        out.media = attr(element, "media", out.media);
        out.initialization = attr(element, "initialization", out.initialization);
        out.timescale = longNumber(attr(element, "timescale", ""), out.timescale);
        out.duration = longNumber(attr(element, "duration", ""), out.duration);
        out.startNumber = longNumber(attr(element, "startNumber", ""), out.startNumber);
        out.presentationTimeOffset = longNumber(attr(element, "presentationTimeOffset", ""),
                out.presentationTimeOffset);
        Element initialization = child(element, "Initialization");
        if (initialization != null) {
            out.init = new Initialization();
            out.init.source = attr(initialization, "sourceURL", "");
            out.init.range = attr(initialization, "range", "");
        }
        Element timeline = child(element, "SegmentTimeline");
        if (timeline != null) {
            out.timeline.clear();
            for (Element entry : children(timeline, "S")) {
                TimelineEntry item = new TimelineEntry();
                item.time = longNumber(attr(entry, "t", ""), -1);
                item.duration = longNumber(attr(entry, "d", ""), 0);
                item.repeat = (int) longNumber(attr(entry, "r", ""), 0);
                out.timeline.add(item);
            }
        }
        return out;
    }

    private static SegmentList segmentList(Element element, SegmentList parent) {
        if (element == null) return parent;
        SegmentList out = new SegmentList();
        if (parent != null) {
            out.init = parent.init;
            out.urls.addAll(parent.urls);
        }
        Element initialization = child(element, "Initialization");
        if (initialization != null) {
            out.init = new Initialization();
            out.init.source = attr(initialization, "sourceURL", "");
            out.init.range = attr(initialization, "range", "");
        }
        List<Element> urls = children(element, "SegmentURL");
        if (!urls.isEmpty()) {
            out.urls.clear();
            for (Element url : urls) {
                SegmentUrl item = new SegmentUrl();
                item.media = attr(url, "media", "");
                item.range = attr(url, "mediaRange", "");
                out.urls.add(item);
            }
        }
        return out;
    }

    private static String substitute(String template, String id, long bandwidth,
                                     long number, long time) {
        String escaped = template.replace("$$", "\u0000");
        Matcher matcher = TEMPLATE_VAR.matcher(escaped);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            long value;
            switch (matcher.group(1)) {
                case "RepresentationID":
                    matcher.appendReplacement(out, Matcher.quoteReplacement(id));
                    continue;
                case "Bandwidth":
                    value = bandwidth;
                    break;
                case "Time":
                    value = time;
                    break;
                default:
                    value = number;
                    break;
            }
            String replacement = matcher.group(2) == null
                    ? Long.toString(value)
                    : String.format(Locale.ROOT, "%0" + matcher.group(2) + "d", value);
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString().replace("\u0000", "$");
    }

    private static String resolve(String base, String relative) {
        if (relative == null || relative.trim().isEmpty()) return base;
        try {
            return URI.create(base).resolve(relative.trim()).toString();
        } catch (Exception ignored) {
            return relative.trim();
        }
    }

    private static String range(String value) throws IOException {
        if (value == null) return "";
        String range = value.trim();
        if (range.isEmpty()) return "";
        if (!range.matches("\\d+-\\d*") && !range.matches("\\d*-\\d+")) {
            throw new IOException("Byte-range DASH tidak valid");
        }
        return range;
    }

    private static double duration(String value) {
        if (value == null || value.isEmpty()) return -1;
        Matcher matcher = DURATION.matcher(value);
        if (!matcher.matches()) return -1;
        double days = decimal(matcher.group(1));
        double hours = decimal(matcher.group(2));
        double minutes = decimal(matcher.group(3));
        double seconds = decimal(matcher.group(4));
        return days * 86400 + hours * 3600 + minutes * 60 + seconds;
    }

    private static double decimal(String value) {
        if (value == null || value.isEmpty()) return 0;
        try {
            return Double.parseDouble(value);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static long longNumber(String value, long fallback) {
        if (value == null || value.isEmpty()) return fallback;
        try {
            return Long.parseLong(value);
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static int integer(String value, int fallback) {
        long parsed = longNumber(value, fallback);
        return parsed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) parsed;
    }

    private static String attr(Element element, String name, String fallback) {
        String value = element.getAttribute(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String text(Element element) {
        return element == null ? "" : element.getTextContent().trim();
    }

    private static Element child(Element parent, String name) {
        for (Element item : children(parent, name)) return item;
        return null;
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> out = new ArrayList<>();
        if (parent == null) return out;
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element && name.equals(local((Element) node))) {
                out.add((Element) node);
            }
        }
        return out;
    }

    private static boolean containsElement(Element parent, String name) {
        if (name.equals(local(parent))) return true;
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element && containsElement((Element) node, name)) return true;
        }
        return false;
    }

    private static String local(Element element) {
        String local = element.getLocalName();
        if (local != null) return local;
        String name = element.getNodeName();
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private static void feature(DocumentBuilderFactory factory, String name, boolean value) {
        try {
            factory.setFeature(name, value);
        } catch (Exception ignored) {
        }
    }

    private static void attribute(DocumentBuilderFactory factory, String name, String value) {
        try {
            factory.setAttribute(name, value);
        } catch (Exception ignored) {
        }
    }
}
