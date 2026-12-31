// SPDX-License-Identifier: AGPL-3.0-or-later
// Test-only transport. Exercise the bundled parsers and TXT merger without external sites.
import cn.hutool.json.JSONObject;
import com.pcdd.sonovel.context.HttpClientContext;
import com.pcdd.sonovel.core.AppConfigLoader;
import java.net.SocketTimeoutException;
import java.nio.file.*;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.*;

public class WorkerFixture {
    public static void main(String[] args) throws Exception {
        Path engine = Path.of(args[0]);
        String mode = args[1];
        String url = "https://example.invalid/book";
        System.setProperty("config.file",engine.resolve("config.ini").toString());
        var cfg = AppConfigLoader.APP_CONFIG;
        cfg.setActiveRules(Path.of("../rules.json").toAbsolutePath().toString());
        cfg.setDownloadPath(Path.of(".").toAbsolutePath().normalize().toString());
        cfg.setEnableProgressbar(0);
        cfg.setEnableRetry(1);
        cfg.setMaxRetries(2);
        cfg.setRetryMinInterval(500);
        cfg.setMinInterval(1);
        cfg.setMaxInterval(2);
        var counts = new ConcurrentHashMap<String,Integer>();
        HttpClientContext.set(NovelWorker.withDiagnostics(new OkHttpClient()).newBuilder().addInterceptor(chain -> {
            String path = chain.request().url().encodedPath();
            int n = counts.merge(path, 1, Integer::sum);
            String html;
            if (path.equals("/search")) {
                // Exact matches can appear after the first 20 related titles.
                var rows = new StringBuilder();
                for (int i = 1; i <= 20; i++)
                    rows.append("<article><a href='/related").append(i).append("'>测试书续集").append(i).append("</a><b>作者</b></article>");
                html = "<html><body>" + rows + "<article><a href='/book'>测试书</a><b>作者</b></article></body></html>";
            } else if (path.startsWith("/related")) {
                if (!counts.containsKey("/book")) throw new AssertionError("Exact match was not checked first");
                if (path.equals("/related1")) throw new SocketTimeoutException("slow edition");
                html = "<h1>测试书续集</h1><b>作者</b>"; // Empty TOC
            } else if (path.equals("/book")) {
                html = """
                    <html><head><meta charset="utf-8"></head><body><h1>测试书</h1><b>作者</b>
                    <a href="/one">第一章</a><a href="/two">第二章</a><a href="/three">第三章</a>
                    </body></html>
                    """;
            } else {
                if (path.equals("/two") && mode.startsWith("http"))
                    return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(Integer.parseInt(mode.substring(4))).message("test")
                        .body(ResponseBody.create("",MediaType.get("text/html"))).build();
                if (path.equals("/two") && mode.equals("tls"))
                    throw new javax.net.ssl.SSLHandshakeException("test");
                if (mode.equals("empty") || (path.equals("/two") && !mode.equals("resume")) ||
                    (path.equals("/one") && n == 1 && mode.equals("strict")))
                    throw new SocketTimeoutException("simulated timeout");
                html = "<html><body><div id='text'><p>chapter" + path + "</p></div></body></html>";
            }
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(ResponseBody.create(html,MediaType.get("text/html"))).build();
        }).build());
        try {
            if (mode.equals("search")) {
                var sources = com.pcdd.sonovel.utils.SourceUtils.getSearchableSources();
                var query = new JSONObject().set("query","测试书").set("disabled",java.util.List.of("https://example.invalid/"));
                try {
                    NovelWorker.search(query,sources,8);
                    throw new AssertionError("Disabled source was queried");
                } catch (IllegalArgumentException e) {
                    if (!e.getMessage().contains("没有启用")) throw e;
                }
                query.remove("disabled");
                NovelWorker.search(query,sources,9);
                if (Files.exists(Path.of("preview.json"))) throw new AssertionError("Search replaced the active preview");
                NovelWorker.preview(url, 10);
                var snapshot = new JSONObject(Files.readString(Path.of("preview.json")));
                if (snapshot.getJSONArray("chapters").size() != 3 || counts.get("/book") != 1)
                    throw new AssertionError("Preview did not reuse the checked directory");
                for (int i = 1; i <= 20; i++)
                    if (counts.remove("/related" + i) != 1) throw new AssertionError("Missing check " + i);
            } else if (mode.equals("preview")) {
                NovelWorker.preview(url, 9);
            } else {
                var req = new JSONObject().set("url",url).set("start",1).set("end",3).set("format","txt")
                    .set("skipFailed",!mode.equals("strict"));
                NovelWorker.download(cfg,req,Path.of("../cache"));
            }
        } catch (IllegalArgumentException e) {
            if (!(mode.equals("strict") && e.getMessage().contains("部分章节")) &&
                !(mode.equals("empty") && e.getMessage().contains("全部章节"))) throw e;
        }
        System.out.println("calls="+new java.util.TreeMap<>(counts));
        System.exit(0);
    }
}
