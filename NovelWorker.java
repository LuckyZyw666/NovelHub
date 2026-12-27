// SPDX-License-Identifier: AGPL-3.0-or-later
// One isolated request per process. No web listener or interactive terminal.
import cn.hutool.json.JSONUtil;
import cn.hutool.json.JSONObject;
import com.pcdd.sonovel.context.*;
import com.pcdd.sonovel.core.*;
import com.pcdd.sonovel.handler.CrawlerPostHandler;
import com.pcdd.sonovel.model.*;
import com.pcdd.sonovel.parser.*;
import com.pcdd.sonovel.utils.FileUtils;
import com.pcdd.sonovel.utils.SourceUtils;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class NovelWorker {
    private static final PrintStream pipe = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    private static final Set<String> formats = Set.of("txt", "epub", "pdf");

    private static void emit(String type, Object data) {
        pipe.println(JSONUtil.toJsonStr(Map.of("type",type, "data",data)));
    }

    public static void main(String[] args) {
        System.setOut(System.err);
        try {
            var request = JSONUtil.parseObj(new String(System.in.readAllBytes(), StandardCharsets.UTF_8));
            var engine = Path.of(args[0]).toAbsolutePath();
            System.setProperty("config.file", engine.resolve("config.ini").toString());
            AppConfig cfg = AppConfigLoader.APP_CONFIG;
            cfg.setActiveRules(engine.resolve("rules/main.json").toString());
            cfg.setCfBypass(null);
            cfg.setEnableProgressbar(0);
            cfg.setPreserveChapterCache(1);
            cfg.setDownloadPath(Path.of(".").toAbsolutePath().normalize().toString());
            HttpClientContext.set(OkHttpClientFactory.create(cfg));
            switch (request.getStr("action","")) {
                case "search" -> search(request.getStr("query","").strip());
                case "preview", "download" -> book(cfg, request);
                case "check" -> emit("checked", SourceUtils.getSearchableSources().size());
                default -> throw new IllegalArgumentException("未知操作");
            }
            System.exit(0);
        } catch (Throwable ex) {
            String reason = ex.getMessage();
            if (ex instanceof java.io.InterruptedIOException)
                reason = "连接书源超时，请稍后重试或换源。";
            else if (ex instanceof java.net.UnknownHostException)
                reason = "无法连接书源，请检查网络或换源。";
            else if (!(ex instanceof IllegalArgumentException) || reason == null || reason.length() > 90)
                reason = "书源暂时不可用或页面已变更，请尝试其他书源。（" + ex.getClass().getSimpleName() + "）";
            emit("error", reason);
            System.exit(1);
        }
    }

    private static boolean matches(Rule r, String url) {
        if (r.isDisabled() || url == null || url.length() > 2048) return false;
        try {
            URI u = URI.create(url), base = URI.create(r.getUrl());
            return u.getUserInfo() == null && u.getPort() == -1
                && ("http".equals(u.getScheme()) || "https".equals(u.getScheme()))
                && base.getHost().equalsIgnoreCase(u.getHost()) && u.getPath() != null && u.getPath().length() > 1;
        } catch (Exception ex) { return false; }
    }

    private static void search(String query) throws Exception {
        if (query.isBlank() || query.length() > 100) throw new IllegalArgumentException("请输入 1 到 100 字的书名或作者。");
        List<Source> sources = SourceUtils.getSearchableSources();
        // Return early matches immediately, even if another site is unavailable.
        try (var pool = Executors.newFixedThreadPool(6)) {
            var tasks = new ExecutorCompletionService<List<SearchResult>>(pool);
            for (Source source : sources) tasks.submit(() -> {
                source.config.setSearchLimit(20);
                var items = new SearchParser(source.config).parse(query);
                return items.stream().filter(b -> matches(source.rule, b.getUrl())).limit(20).toList();
            });
            int hits = 0;
            for (int n=1; n<=sources.size(); n++) {
                List<SearchResult> items;
                try { items = tasks.take().get(); }
                catch (ExecutionException e) { items = List.of(); }
                if (!items.isEmpty()) hits++;
                emit("results", Map.of("checked", n, "total", sources.size(), "hits", hits, "items", items));
            }
        }
        emit("searched", sources.size());
    }

    // Some sources intermittently time out loading the same book page.
    private static <T> T readPage(Callable<T> action) throws Exception {
        try { return action.call(); }
        catch (java.io.InterruptedIOException | java.net.SocketException transientFailure) {
            Thread.sleep(1100);
            return action.call();
        }
    }

    private static void book(AppConfig cfg, JSONObject req) throws Exception {
        String url = req.getStr("url","");
        Rule rule = SourceUtils.getActivatedRules().stream().filter(r -> matches(r,url)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("未匹配到内置书源，请输入书名搜索，或粘贴支持的书籍详情页链接。"));
        cfg.setSourceId(rule.getId());
        var chapters = readPage(() -> new TocParser(cfg).parseAll(url));
        if (chapters.isEmpty()) throw new IllegalArgumentException("此书源没有返回目录，请换一个书源重试。");
        var meta = readPage(() -> new BookParser(cfg).parse(url));
        if ("preview".equals(req.getStr("action"))) {
            var titles = chapters.stream().limit(8).map(Chapter::getTitle).toList();
            emit("preview", Map.of("title", meta.getBookName(), "author", meta.getAuthor(),
                "source", rule.getName(), "url",url, "count",chapters.size(), "titles",titles,
                "intro", Objects.toString(meta.getIntro(),"")));
            return;
        }

        int start = req.getInt("start",0), end = req.getInt("end",0);
        String format = req.getStr("format","");
        if (!formats.contains(format) || start < 1 || end < start || end > chapters.size())
            throw new IllegalArgumentException("格式或章节范围无效，目录可能已更新，请重新预览。");
        cfg.setExtName(format);
        var selected = chapters.subList(start-1,end);
        // Use a fresh directory and merge only after every requested chapter was rendered.
        BookContext.set(meta);
        Path tmp = Files.createDirectory(Path.of("chapters").toAbsolutePath());
        var parser = new ChapterParser(cfg);
        int concurrency = cfg.getConcurrency();
        int limit = concurrency <= 0 ? 4 : Math.min(4,concurrency);
        try (var pool = Executors.newFixedThreadPool(limit)) {
            var tasks = new ExecutorCompletionService<Void>(pool);
            for (int k=0; k<selected.size(); k++) {
                final Chapter c = selected.get(k);
                final int number = start+k;
                tasks.submit(() -> {
                    Chapter rendered = parser.parse(c);
                    if (rendered == null || rendered.getContent() == null || rendered.getContent().isBlank())
                        throw new IOException("empty");
                    String title = FileUtils.sanitizeFileName(Objects.toString(rendered.getTitle(),"章节"));
                    if (title.length() > 55) title = title.substring(0,55);
                    String ext = "txt".equals(format) ? ".txt" : ".html";
                    Files.writeString(tmp.resolve(number+"_"+title+ext), rendered.getContent(), StandardCharsets.UTF_8);
                    return null;
                });
            }
            int total = selected.size();
            for (int n=1; n<=total; n++) {
                try { tasks.take().get(); }
                catch (ExecutionException e) {
                    pool.shutdownNow();
                    throw new IllegalArgumentException("部分章节读取失败，未生成缺章文件。请换源或稍后重试。");
                }
                emit("progress", Map.of("done",n,"total",total));
            }
        }
        new CrawlerPostHandler(cfg).handle(tmp.toFile());
        try (var files = Files.list(tmp.getParent())) {
            Path result = files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith("."+format))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("生成文件失败，请尝试其他格式。"));
            if (Files.size(result) == 0) throw new IllegalArgumentException("输出文件为空。");
            emit("complete",result.getFileName().toString());
        }
    }
}
