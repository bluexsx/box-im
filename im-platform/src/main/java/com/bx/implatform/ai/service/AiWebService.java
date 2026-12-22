package com.bx.implatform.ai.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 免 Key 开箱即用的实时联网服务（针对国内云服务器直连实测优化）：
 * 1. 实时天气与未来 5 天预报：Open-Meteo Geocoding + Forecast（免费免 Key，支持中文城市名，毫秒级响应）
 * 2. 实时联网搜索：Bing 中文 RSS + HTML 双通道兜底（国内服务器直连稳定，返回实时新闻/技术文档/公开网页）
 * 3. 公开网页正文抓取：带严格 SSRF 内网地址防护，禁止访问私网/回环/云元数据 IP
 */
@Slf4j
@Service
public class AiWebService {

    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final Pattern TITLE_PATTERN = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BING_ALGO_PATTERN = Pattern.compile("<li class=\"b_algo\".*?</li>", Pattern.DOTALL);
    private static final Pattern HREF_PATTERN = Pattern.compile("<h2[^>]*>.*?<a[^>]*href=\"(https?://[^\"]+)\"[^>]*>(.*?)</a>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern SCRIPT_STYLE_PATTERN = Pattern.compile("<(script|style|noscript|svg|iframe)[^>]*>.*?</\\1>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    // 网页抓取客户端禁止自动跟随重定向，防止重定向绕过 SSRF 校验
    private final HttpClient strictNoRedirectClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(8))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    // ==================== 1. 实时天气与预报 ====================

    public JSONObject getWeather(String rawCity) {
        String city = cleanCityName(rawCity);
        if (StrUtil.isBlank(city)) {
            return new JSONObject().fluentPut("ok", false).fluentPut("error", "请提供城市名称，例如：南京、北京、上海");
        }
        try {
            JSONObject geo = geocodeCity(city);
            if (geo == null && city.length() > 2 && (city.endsWith("市") || city.endsWith("区") || city.endsWith("县"))) {
                geo = geocodeCity(city.substring(0, city.length() - 1));
            }
            if (geo == null) {
                // 地理库未命中时用联网搜索兜底
                JSONObject searchFallback = webSearch(city + " 今天天气预报", 4);
                searchFallback.put("city", city);
                searchFallback.put("source", "web_search_fallback");
                return searchFallback;
            }

            double lat = geo.getDoubleValue("latitude");
            double lon = geo.getDoubleValue("longitude");
            String resolvedName = StrUtil.blankToDefault(geo.getString("name"), city);
            String admin1 = StrUtil.blankToDefault(geo.getString("admin1"), "");
            String country = StrUtil.blankToDefault(geo.getString("country"), "");
            String tz = StrUtil.blankToDefault(geo.getString("timezone"), "Asia/Shanghai");

            String forecastUrl = String.format(
                "https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s"
                    + "&current=temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m"
                    + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
                    + "&timezone=%s&forecast_days=5",
                lat, lon, URLEncoder.encode(tz, StandardCharsets.UTF_8)
            );
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(forecastUrl))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return new JSONObject().fluentPut("ok", false).fluentPut("error", "天气服务返回 HTTP " + resp.statusCode());
            }

            JSONObject root = JSON.parseObject(resp.body());
            JSONObject current = root.getJSONObject("current");
            JSONObject daily = root.getJSONObject("daily");

            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("source", "Open-Meteo 实时气象数据");
            result.put("location", String.join(" ", List.of(country, admin1, resolvedName).stream().filter(StrUtil::isNotBlank).toList()));
            result.put("timezone", tz);

            if (current != null) {
                JSONObject curOut = new JSONObject();
                curOut.put("observationTime", current.getString("time"));
                int code = current.getIntValue("weather_code");
                curOut.put("weather", describeWmoCode(code));
                curOut.put("temperatureC", current.getDouble("temperature_2m"));
                curOut.put("apparentTemperatureC", current.getDouble("apparent_temperature"));
                curOut.put("humidityPercent", current.getInteger("relative_humidity_2m"));
                curOut.put("windSpeedKmh", current.getDouble("wind_speed_10m"));
                curOut.put("precipitationMm", current.getDouble("precipitation"));
                result.put("current", curOut);
            }

            if (daily != null) {
                JSONArray dates = daily.getJSONArray("time");
                JSONArray codes = daily.getJSONArray("weather_code");
                JSONArray maxTs = daily.getJSONArray("temperature_2m_max");
                JSONArray minTs = daily.getJSONArray("temperature_2m_min");
                JSONArray rainProbs = daily.getJSONArray("precipitation_probability_max");
                JSONArray days = new JSONArray();
                int n = dates != null ? dates.size() : 0;
                for (int i = 0; i < n; i++) {
                    JSONObject d = new JSONObject();
                    d.put("date", dates.getString(i));
                    if (codes != null && i < codes.size()) d.put("weather", describeWmoCode(codes.getIntValue(i)));
                    if (minTs != null && i < minTs.size()) d.put("minC", minTs.getDouble(i));
                    if (maxTs != null && i < maxTs.size()) d.put("maxC", maxTs.getDouble(i));
                    if (rainProbs != null && i < rainProbs.size()) d.put("precipProbPercent", rainProbs.getInteger(i));
                    days.add(d);
                }
                result.put("forecastDays", days);
            }

            log.info("实时天气查询成功: city={}, location={}", city, result.getString("location"));
            return result;
        } catch (Exception e) {
            log.warn("查询城市 {} 天气异常: {}", city, e.getMessage());
            return new JSONObject().fluentPut("ok", false).fluentPut("error", "天气查询异常: " + e.getMessage());
        }
    }

    private JSONObject geocodeCity(String city) throws Exception {
        String url = "https://geocoding-api.open-meteo.com/v1/search?name="
            + URLEncoder.encode(city, StandardCharsets.UTF_8)
            + "&count=3&language=zh&format=json";
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", USER_AGENT)
            .GET()
            .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            return null;
        }
        JSONObject root = JSON.parseObject(resp.body());
        JSONArray results = root != null ? root.getJSONArray("results") : null;
        if (results == null || results.isEmpty()) {
            return null;
        }
        // 优先匹配中国城市（常见中文地名消歧），否则取第一条人口最高结果
        for (int i = 0; i < results.size(); i++) {
            JSONObject item = results.getJSONObject(i);
            if ("CN".equalsIgnoreCase(item.getString("country_code"))) {
                return item;
            }
        }
        return results.getJSONObject(0);
    }

    private String cleanCityName(String raw) {
        if (StrUtil.isBlank(raw)) return "";
        String s = raw.trim()
            .replace("天气怎么样", "")
            .replace("天气预报", "")
            .replace("天气", "")
            .replace("今天", "")
            .replace("明天", "")
            .replace("实时", "")
            .trim();
        return s;
    }

    private String describeWmoCode(int code) {
        return switch (code) {
            case 0 -> "晴";
            case 1 -> "大部晴朗";
            case 2 -> "多云";
            case 3 -> "阴";
            case 45, 48 -> "雾";
            case 51 -> "小毛毛雨";
            case 53 -> "中毛毛雨";
            case 55 -> "浓毛毛雨";
            case 56, 57 -> "冻毛毛雨";
            case 61 -> "小雨";
            case 63 -> "中雨";
            case 65 -> "大雨";
            case 66, 67 -> "冻雨";
            case 71 -> "小雪";
            case 73 -> "中雪";
            case 75 -> "大雪";
            case 77 -> "雪粒";
            case 80 -> "小阵雨";
            case 81 -> "中阵雨";
            case 82 -> "强阵雨";
            case 85, 86 -> "阵雪";
            case 95 -> "雷阵雨";
            case 96, 99 -> "雷阵雨伴冰雹";
            default -> "天气代码(" + code + ")";
        };
    }

    // ==================== 2. 实时联网搜索（Bing RSS + HTML 双通道） ====================

    public JSONObject webSearch(String query, int limit) {
        String q = StrUtil.blankToDefault(query, "").trim();
        if (q.isEmpty()) {
            return new JSONObject().fluentPut("ok", false).fluentPut("error", "搜索关键词不能为空");
        }
        int maxResults = Math.max(1, Math.min(10, limit));
        JSONArray items = new JSONArray();

        try {
            items = searchBingRss(q, maxResults);
            if (items.isEmpty()) {
                items = searchBingHtml(q, maxResults);
            }
            JSONObject res = new JSONObject();
            res.put("ok", !items.isEmpty());
            res.put("query", q);
            res.put("engine", "Bing 实时搜索");
            res.put("count", items.size());
            res.put("results", items);
            if (items.isEmpty()) {
                res.put("note", "未检索到相关网页结果，建议精简或更换搜索关键词重试");
            }
            log.info("实时联网搜索完成: query='{}', hits={}", q, items.size());
            return res;
        } catch (Exception e) {
            log.warn("实时联网搜索异常 query='{}': {}", q, e.getMessage());
            return new JSONObject()
                .fluentPut("ok", false)
                .fluentPut("query", q)
                .fluentPut("count", 0)
                .fluentPut("error", "联网搜索异常: " + e.getMessage());
        }
    }

    private JSONArray searchBingRss(String query, int limit) {
        JSONArray arr = new JSONArray();
        try {
            String url = "https://cn.bing.com/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&format=rss";
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .GET()
                .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body() == null || resp.body().length == 0) {
                return arr;
            }
            Document doc = parseXmlSafely(resp.body());
            NodeList itemNodes = doc.getElementsByTagName("item");
            for (int i = 0; i < itemNodes.getLength() && arr.size() < limit; i++) {
                Element el = (Element) itemNodes.item(i);
                String title = childText(el, "title");
                String link = childText(el, "link");
                String desc = childText(el, "description");
                String pubDate = childText(el, "pubDate");
                if (StrUtil.isBlank(title) && StrUtil.isBlank(desc)) {
                    continue;
                }
                JSONObject item = new JSONObject();
                item.put("title", StrUtil.sub(cleanHtmlText(title), 0, 160));
                item.put("url", link);
                item.put("snippet", StrUtil.sub(cleanHtmlText(desc), 0, 360));
                if (StrUtil.isNotBlank(pubDate)) {
                    item.put("pubDate", pubDate);
                }
                arr.add(item);
            }
        } catch (Exception e) {
            log.debug("Bing RSS 搜索解析失败，准备回退 HTML: {}", e.getMessage());
        }
        return arr;
    }

    private JSONArray searchBingHtml(String query, int limit) {
        JSONArray arr = new JSONArray();
        try {
            String url = "https://cn.bing.com/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .GET()
                .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return arr;
            }
            Matcher m = BING_ALGO_PATTERN.matcher(resp.body());
            while (m.find() && arr.size() < limit) {
                String li = m.group();
                Matcher hm = HREF_PATTERN.matcher(li);
                String link = "";
                String title = "";
                if (hm.find()) {
                    link = hm.group(1);
                    title = cleanHtmlText(hm.group(2));
                }
                String plain = cleanHtmlText(li);
                if (StrUtil.isBlank(title) && StrUtil.isBlank(plain)) {
                    continue;
                }
                JSONObject item = new JSONObject();
                item.put("title", StrUtil.isNotBlank(title) ? StrUtil.sub(title, 0, 160) : StrUtil.sub(plain, 0, 80));
                item.put("url", link);
                item.put("snippet", StrUtil.sub(plain, 0, 360));
                arr.add(item);
            }
        } catch (Exception e) {
            log.debug("Bing HTML 搜索失败: {}", e.getMessage());
        }
        return arr;
    }

    // ==================== 3. 公开网页正文抓取（严格 SSRF 防护） ====================

    public JSONObject fetchWebpage(String rawUrl) {
        String url = StrUtil.blankToDefault(rawUrl, "").trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return new JSONObject().fluentPut("ok", false).fluentPut("error", "仅支持 http:// 或 https:// 公开网页链接");
        }
        try {
            String currentUrl = url;
            HttpResponse<byte[]> resp = null;
            for (int hops = 0; hops < 4; hops++) {
                URI uri = URI.create(currentUrl);
                validatePublicUri(uri);

                HttpRequest req = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,text/plain,application/json;q=0.9,*/*;q=0.5")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .GET()
                    .build();
                resp = strictNoRedirectClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                int code = resp.statusCode();
                if (code >= 300 && code < 400) {
                    String loc = resp.headers().firstValue("location").orElse("");
                    if (StrUtil.isBlank(loc)) {
                        break;
                    }
                    currentUrl = uri.resolve(loc).toString();
                    continue;
                }
                break;
            }

            if (resp == null || resp.statusCode() < 200 || resp.statusCode() >= 300) {
                int st = resp != null ? resp.statusCode() : 0;
                return new JSONObject().fluentPut("ok", false).fluentPut("url", url).fluentPut("error", "网页请求失败，HTTP " + st);
            }

            byte[] raw = resp.body() != null ? resp.body() : new byte[0];
            int maxLen = Math.min(raw.length, 512 * 1024);
            String html = new String(raw, 0, maxLen, StandardCharsets.UTF_8);

            String title = "";
            Matcher tm = TITLE_PATTERN.matcher(html);
            if (tm.find()) {
                title = cleanHtmlText(tm.group(1));
            }
            String text = cleanHtmlText(html);
            if (text.length() > 4000) {
                text = text.substring(0, 4000) + "\n...[网页较长，已截取前 4000 字]";
            }
            return new JSONObject()
                .fluentPut("ok", true)
                .fluentPut("url", currentUrl)
                .fluentPut("title", title)
                .fluentPut("content", text);
        } catch (Exception e) {
            return new JSONObject().fluentPut("ok", false).fluentPut("url", url).fluentPut("error", "读取网页失败: " + e.getMessage());
        }
    }

    private void validatePublicUri(URI uri) throws Exception {
        String scheme = StrUtil.blankToDefault(uri.getScheme(), "").toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("仅允许 http/https 协议");
        }
        String host = StrUtil.blankToDefault(uri.getHost(), "").toLowerCase();
        if (host.isEmpty() || "localhost".equals(host) || host.endsWith(".local") || host.endsWith(".internal")) {
            throw new IllegalArgumentException("出于安全限制，不允许访问内网或本地地址");
        }
        InetAddress[] addrs = InetAddress.getAllByName(host);
        for (InetAddress addr : addrs) {
            if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
                throw new IllegalArgumentException("出于安全限制，目标域名解析为内网或保留 IP，已拦截");
            }
            byte[] b = addr.getAddress();
            // 额外拦截 CGNAT 100.64.0.0/10 与 IPv6 ULA fc00::/7
            if (b.length == 4) {
                int first = b[0] & 0xFF;
                int second = b[1] & 0xFF;
                if (first == 100 && second >= 64 && second <= 127) {
                    throw new IllegalArgumentException("不允许访问保留内网段");
                }
            } else if (b.length == 16 && (b[0] & 0xFE) == 0xFC) {
                throw new IllegalArgumentException("不允许访问 IPv6 私有地址段");
            }
        }
    }

    private Document parseXmlSafely(byte[] xmlBytes) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        DocumentBuilder builder = dbf.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xmlBytes));
    }

    private String childText(Element parent, String tag) {
        NodeList list = parent.getElementsByTagName(tag);
        if (list == null || list.getLength() == 0) {
            return "";
        }
        return StrUtil.blankToDefault(list.item(0).getTextContent(), "").trim();
    }

    private String cleanHtmlText(String html) {
        if (StrUtil.isBlank(html)) return "";
        String s = SCRIPT_STYLE_PATTERN.matcher(html).replaceAll(" ");
        s = s.replaceAll("<[^>]+>", " ");
        s = s.replace("&nbsp;", " ")
            .replace("&ensp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#0183;", "·")
            .replace("&middot;", "·");
        return s.replaceAll("\\s+", " ").trim();
    }
}
