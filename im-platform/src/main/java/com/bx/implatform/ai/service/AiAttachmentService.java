package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.bx.implatform.thirdparty.storage.FileStorageAPI;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.coobird.thumbnailator.Thumbnails;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 聊天文件附件与图片读取/解析服务：
 * - 通过 FileStorageAPI 直接从 MinIO/OSS/COS 读取聊天附件字节，不依赖公网回环；
 * - 原生支持 PDF（PDFBox）、DOCX / XLSX / PPTX（安全防 XXE 解析）、以及各类纯文本/代码/Markdown/CSV/JSON/XML/YAML/日志；
 * - 图片支持读取并自动压缩转 Base64 Data URI，供支持多模态视觉的大模型直接识图；
 * - 内置轻量 LRU 缓存，避免多轮对话反复下载解析同一附件。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiAttachmentService {

    private static final int MAX_FILE_BYTES = 15 * 1024 * 1024;
    private static final int MAX_IMAGE_RAW_BYTES = 15 * 1024 * 1024;
    private static final int MAX_IMAGE_INLINE_BYTES = 1_500_000;
    private static final int MAX_SINGLE_FILE_CHARS = 12_000;

    private static final Set<String> PLAIN_TEXT_EXTS = Set.of(
        "txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml",
        "ini", "conf", "cfg", "properties", "log", "sql", "html", "htm", "css", "scss", "less",
        "js", "mjs", "cjs", "ts", "tsx", "jsx", "vue", "java", "kt", "groovy", "scala",
        "py", "go", "rs", "c", "h", "cpp", "hpp", "cc", "cs", "php", "rb", "swift",
        "sh", "bash", "zsh", "bat", "cmd", "ps1", "dockerfile", "makefile", "gitignore", "env", "toml"
    );

    private final FileStorageAPI fileStorageAPI;

    private final Map<String, FileAttachment> fileCache = Collections.synchronizedMap(
        new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, FileAttachment> eldest) {
                return size() > 64;
            }
        }
    );

    @Data
    @AllArgsConstructor
    public static class FileAttachment {
        private String name;
        private long size;
        private String url;
        private boolean parsed;
        private String extractedText;
        private String note;
    }

    @Data
    @AllArgsConstructor
    public static class ImageAttachment {
        private String url;
        private Integer width;
        private Integer height;
        private String dataUrl;
        private String note;
    }

    public FileAttachment extractFileAttachment(String messageJson) {
        String name = "未命名文件";
        long size = 0L;
        String url = "";
        try {
            JSONObject obj = JSON.parseObject(messageJson);
            if (obj != null) {
                name = StrUtil.blankToDefault(obj.getString("name"), "未命名文件");
                size = obj.getLongValue("size");
                url = StrUtil.blankToDefault(obj.getString("url"), "");
            }
        } catch (Exception e) {
            return new FileAttachment(name, size, url, false, "", "文件消息元数据解析失败");
        }

        if (StrUtil.isBlank(url)) {
            return new FileAttachment(name, size, url, false, "", "文件缺少下载地址");
        }

        String cacheKey = url + "|" + name;
        FileAttachment cached = fileCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        FileAttachment result = loadAndParseFile(name, size, url);
        if (result.isParsed()) {
            fileCache.put(cacheKey, result);
        }
        return result;
    }

    public ImageAttachment extractImageAttachment(String messageJson) {
        String originUrl = "";
        String thumbUrl = "";
        Integer width = null;
        Integer height = null;
        try {
            JSONObject obj = JSON.parseObject(messageJson);
            if (obj != null) {
                originUrl = StrUtil.blankToDefault(obj.getString("originUrl"), "");
                thumbUrl = StrUtil.blankToDefault(obj.getString("thumbUrl"), "");
                width = obj.getInteger("width");
                height = obj.getInteger("height");
            }
        } catch (Exception e) {
            return new ImageAttachment("", null, null, null, "图片元数据解析失败");
        }

        String targetUrl = StrUtil.isNotBlank(originUrl) ? originUrl : thumbUrl;
        if (StrUtil.isBlank(targetUrl)) {
            return new ImageAttachment("", width, height, null, "图片缺少地址");
        }

        try {
            byte[] bytes = readBytesFromStorage(targetUrl);
            if ((bytes == null || bytes.length == 0) && StrUtil.isNotBlank(thumbUrl) && !thumbUrl.equals(targetUrl)) {
                bytes = readBytesFromStorage(thumbUrl);
                targetUrl = thumbUrl;
            }
            if (bytes == null || bytes.length == 0) {
                return new ImageAttachment(targetUrl, width, height, null, "无法从对象存储读取图片");
            }
            if (bytes.length > MAX_IMAGE_RAW_BYTES) {
                return new ImageAttachment(targetUrl, width, height, null, "图片体积超过 15MB 限制");
            }

            String mime = detectImageMime(targetUrl, bytes);
            byte[] payload = bytes;
            if (bytes.length > MAX_IMAGE_INLINE_BYTES) {
                try (ByteArrayInputStream in = new ByteArrayInputStream(bytes);
                     ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    Thumbnails.of(in)
                        .size(1280, 1280)
                        .outputFormat("jpg")
                        .outputQuality(0.82)
                        .toOutputStream(out);
                    payload = out.toByteArray();
                    mime = "image/jpeg";
                } catch (Exception ex) {
                    log.warn("压缩多模态图片失败，尝试使用原图: {}", ex.getMessage());
                }
            }
            String dataUrl = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(payload);
            return new ImageAttachment(targetUrl, width, height, dataUrl, "");
        } catch (Exception e) {
            log.warn("读取聊天图片失败 url={}: {}", targetUrl, e.getMessage());
            return new ImageAttachment(targetUrl, width, height, null, "读取图片异常: " + e.getMessage());
        }
    }

    public String formatFileSize(long size) {
        if (size <= 0) return "未知大小";
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0);
        return String.format("%.2f MB", size / (1024.0 * 1024.0));
    }

    // ==================== 内部读取与多格式解析 ====================

    private FileAttachment loadAndParseFile(String name, long size, String url) {
        if (size > MAX_FILE_BYTES) {
            return new FileAttachment(name, size, url, false, "", "文件体积超过 15MB，暂跳过正文提取");
        }
        byte[] bytes = readBytesFromStorage(url);
        if (bytes == null || bytes.length == 0) {
            return new FileAttachment(name, size, url, false, "", "未能从文件存储读取到附件内容（可能已过期或被清理）");
        }
        if (bytes.length > MAX_FILE_BYTES) {
            return new FileAttachment(name, bytes.length, url, false, "", "文件体积超过 15MB，暂跳过正文提取");
        }
        long realSize = size > 0 ? size : bytes.length;
        String ext = extractExtension(name, url);

        try {
            String rawText;
            if ("pdf".equals(ext)) {
                rawText = parsePdf(bytes);
            } else if ("docx".equals(ext)) {
                rawText = parseDocx(bytes);
            } else if ("xlsx".equals(ext)) {
                rawText = parseXlsx(bytes);
            } else if ("pptx".equals(ext)) {
                rawText = parsePptx(bytes);
            } else if ("doc".equals(ext) || "xls".equals(ext) || "ppt".equals(ext)) {
                return new FileAttachment(name, realSize, url, false, "",
                    "旧版 Office 二进制格式(." + ext + ")暂不支持直接解析，建议另存为 ." + ext + "x / .pdf / .txt 后重新发送");
            } else if (PLAIN_TEXT_EXTS.contains(ext) || looksLikeText(bytes)) {
                rawText = decodeText(bytes);
            } else {
                return new FileAttachment(name, realSize, url, false, "",
                    "该文件格式(." + StrUtil.blankToDefault(ext, "bin") + ")为二进制文件，暂不支持正文提取（支持 PDF/DOCX/XLSX/PPTX/TXT/MD/CSV/JSON/代码等）");
            }

            String cleaned = normalizeWhitespace(rawText);
            if (StrUtil.isBlank(cleaned)) {
                return new FileAttachment(name, realSize, url, false, "", "文件已读取但未提取到可识别文字（可能是扫描件图片 PDF 或空文档）");
            }

            int totalLen = cleaned.length();
            if (totalLen > MAX_SINGLE_FILE_CHARS) {
                cleaned = cleaned.substring(0, MAX_SINGLE_FILE_CHARS)
                    + String.format("\n...[正文较长，已截取前 %d 字，全文共 %d 字]", MAX_SINGLE_FILE_CHARS, totalLen);
            }
            log.info("AI 成功解析聊天附件: name={}, ext={}, bytes={}, extractedChars={}", name, ext, bytes.length, cleaned.length());
            return new FileAttachment(name, realSize, url, true, cleaned, "");
        } catch (Exception e) {
            log.warn("解析聊天附件失败 name={}, ext={}: {}", name, ext, e.getMessage());
            return new FileAttachment(name, realSize, url, false, "", "解析文件失败：" + e.getMessage());
        }
    }

    private byte[] readBytesFromStorage(String fileUrl) {
        String objectKey = fileStorageAPI.resolveObjectKey(fileUrl);
        if (StrUtil.isNotBlank(objectKey)) {
            return fileStorageAPI.getObject(objectKey);
        }
        return null;
    }

    private String parsePdf(byte[] bytes) throws Exception {
        try (PDDocument doc = PDDocument.load(bytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(doc);
        }
    }

    private String parseDocx(byte[] bytes) throws Exception {
        Map<String, byte[]> entries = unzipEntries(bytes, Set.of("word/document.xml"));
        byte[] xml = entries.get("word/document.xml");
        if (xml == null) {
            return "";
        }
        Document doc = parseXmlSafely(xml);
        StringBuilder sb = new StringBuilder();
        NodeList paragraphs = doc.getElementsByTagNameNS("*", "p");
        for (int i = 0; i < paragraphs.getLength(); i++) {
            Node p = paragraphs.item(i);
            StringBuilder line = new StringBuilder();
            collectTextByLocalName(p, "t", line);
            if (line.length() > 0) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private String parseXlsx(byte[] bytes) throws Exception {
        List<String> sharedStrings = new ArrayList<>();
        Map<String, byte[]> sheets = new TreeMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String n = entry.getName();
                if ("xl/sharedStrings.xml".equals(n)) {
                    byte[] data = readZipEntryBounded(zis, 10 * 1024 * 1024);
                    Document ssDoc = parseXmlSafely(data);
                    NodeList sis = ssDoc.getElementsByTagNameNS("*", "si");
                    for (int i = 0; i < sis.getLength(); i++) {
                        StringBuilder item = new StringBuilder();
                        collectTextByLocalName(sis.item(i), "t", item);
                        sharedStrings.add(item.toString());
                    }
                } else if (n.startsWith("xl/worksheets/sheet") && n.endsWith(".xml")) {
                    sheets.put(n, readZipEntryBounded(zis, 10 * 1024 * 1024));
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        int sheetIdx = 1;
        for (Map.Entry<String, byte[]> e : sheets.entrySet()) {
            sb.append("【工作表 ").append(sheetIdx++).append("】\n");
            Document doc = parseXmlSafely(e.getValue());
            NodeList rows = doc.getElementsByTagNameNS("*", "row");
            for (int r = 0; r < rows.getLength(); r++) {
                Element rowEl = (Element) rows.item(r);
                NodeList cells = rowEl.getElementsByTagNameNS("*", "c");
                List<String> vals = new ArrayList<>();
                for (int c = 0; c < cells.getLength(); c++) {
                    Element cell = (Element) cells.item(c);
                    String cellType = cell.getAttribute("t");
                    String val = "";
                    if ("inlineStr".equals(cellType)) {
                        StringBuilder tmp = new StringBuilder();
                        collectTextByLocalName(cell, "t", tmp);
                        val = tmp.toString();
                    } else {
                        NodeList vs = cell.getElementsByTagNameNS("*", "v");
                        if (vs.getLength() > 0) {
                            String raw = vs.item(0).getTextContent();
                            if ("s".equals(cellType)) {
                                try {
                                    int idx = Integer.parseInt(raw.trim());
                                    val = idx >= 0 && idx < sharedStrings.size() ? sharedStrings.get(idx) : raw;
                                } catch (NumberFormatException ignored) {
                                    val = raw;
                                }
                            } else {
                                val = raw;
                            }
                        }
                    }
                    vals.add(val.replace("\n", " ").trim());
                }
                if (vals.stream().anyMatch(StrUtil::isNotBlank)) {
                    sb.append(String.join(" | ", vals)).append('\n');
                }
                if (sb.length() > MAX_SINGLE_FILE_CHARS + 2000) {
                    break;
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private String parsePptx(byte[] bytes) throws Exception {
        Map<Integer, byte[]> slides = new TreeMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String n = entry.getName();
                if (n.startsWith("ppt/slides/slide") && n.endsWith(".xml")) {
                    String numStr = n.substring("ppt/slides/slide".length(), n.length() - ".xml".length());
                    try {
                        int num = Integer.parseInt(numStr);
                        slides.put(num, readZipEntryBounded(zis, 5 * 1024 * 1024));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, byte[]> e : slides.entrySet()) {
            Document doc = parseXmlSafely(e.getValue());
            StringBuilder page = new StringBuilder();
            NodeList paras = doc.getElementsByTagNameNS("*", "p");
            for (int i = 0; i < paras.getLength(); i++) {
                StringBuilder line = new StringBuilder();
                collectTextByLocalName(paras.item(i), "t", line);
                if (line.length() > 0) {
                    page.append(line).append('\n');
                }
            }
            if (page.length() > 0) {
                sb.append("【第 ").append(e.getKey()).append(" 页】\n").append(page).append('\n');
            }
        }
        return sb.toString();
    }

    private Map<String, byte[]> unzipEntries(byte[] zipBytes, Set<String> wanted) throws Exception {
        Map<String, byte[]> map = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (wanted.contains(entry.getName())) {
                    map.put(entry.getName(), readZipEntryBounded(zis, 10 * 1024 * 1024));
                }
            }
        }
        return map;
    }

    private byte[] readZipEntryBounded(ZipInputStream zis, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = zis.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                break;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private Document parseXmlSafely(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        DocumentBuilder builder = dbf.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xmlBytes));
    }

    private void collectTextByLocalName(Node node, String localName, StringBuilder out) {
        if (node == null) return;
        if (node.getNodeType() == Node.ELEMENT_NODE) {
            String ln = node.getLocalName() != null ? node.getLocalName() : node.getNodeName();
            if (localName.equals(ln) || ln.endsWith(":" + localName)) {
                out.append(node.getTextContent());
                return;
            }
        }
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            collectTextByLocalName(children.item(i), localName, out);
        }
    }

    private String decodeText(byte[] bytes) {
        // 剥离 UTF-8 BOM
        int offset = 0;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                .toString();
        } catch (CharacterCodingException e) {
            // 中文 Windows 常见的 GBK / GB18030 自动回退
            Charset gb = Charset.isSupported("GB18030") ? Charset.forName("GB18030") : StandardCharsets.UTF_8;
            return new String(bytes, offset, bytes.length - offset, gb);
        }
    }

    private boolean looksLikeText(byte[] bytes) {
        int sample = Math.min(bytes.length, 4096);
        if (sample == 0) return false;
        int bad = 0;
        for (int i = 0; i < sample; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) return false;
            if (b < 0x09 || (b > 0x0D && b < 0x20)) {
                bad++;
            }
        }
        return (bad * 100 / sample) < 5;
    }

    private String extractExtension(String name, String url) {
        String candidate = StrUtil.isNotBlank(name) && name.contains(".") ? name : url;
        if (StrUtil.isBlank(candidate)) return "";
        int q = candidate.indexOf('?');
        if (q >= 0) candidate = candidate.substring(0, q);
        int dot = candidate.lastIndexOf('.');
        if (dot < 0 || dot == candidate.length() - 1) return "";
        return candidate.substring(dot + 1).trim().toLowerCase();
    }

    private String detectImageMime(String url, byte[] bytes) {
        if (bytes.length >= 4) {
            if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
                return "image/png";
            }
            if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
                return "image/jpeg";
            }
            if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') {
                return "image/gif";
            }
            if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[8] == 'W' && bytes[9] == 'E') {
                return "image/webp";
            }
        }
        String ext = extractExtension("", url);
        return switch (ext) {
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            default -> "image/jpeg";
        };
    }

    private String normalizeWhitespace(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "\n")
            .replace("\r", "\n")
            .replaceAll("\n{3,}", "\n\n")
            .trim();
    }
}
