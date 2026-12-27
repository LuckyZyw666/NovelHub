// SPDX-License-Identifier: AGPL-3.0-or-later
// A persistent lookup process and isolated download processes. No web listener.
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
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

public final class NovelWorker {
    private static final PrintStream pipe = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    private static final Set<String> formats = Set.of("txt", "epub", "pdf");
    private static final Path snapshot = Path.of("preview.json");
    private static final Duration lifetime = Duration.ofDays(7);

    private static void emit(int seq, String type, Object data) {
        pipe.println(JSONUtil.toJsonStr(Map.of("seq",seq, "type",type, "data",data)));
    }

    private static String message(Throwable ex) {
        String reason = ex.getMessage();
        if (ex instanceof InterruptedIOException) return "连接书源超时，请稍后重试或换源。";
        if (ex instanceof java.net.UnknownHostException) return "无法连接书源，请检查网络或换源。";
        if (ex instanceof FileSystemException) return "写入或读取文件失败，请检查磁盘空间和目录权限。";
        if (ex instanceof IllegalArgumentException && reason != null && reason.length() <= 90) return reason;
        return "书源暂时不可用或页面已变更，请尝试其他书源。（" + ex.getClass().getSimpleName() + "）";
    }

    public static void main(String[] args) {
        System.setOut(System.err);
        try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            var engine = Path.of(args[0]).toAbsolutePath();
            System.setProperty("config.file", engine.resolve("config.ini").toString());
            AppConfig cfg = AppConfigLoader.APP_CONFIG;
            cfg.setActiveRules(engine.resolve("rules/main.json").toString());
            cfg.setCfBypass(null);
            cfg.setEnableProgressbar(0);
            cfg.setDownloadPath(Path.of(".").toAbsolutePath().normalize().toString());
            HttpClientContext.set(OkHttpClientFactory.create(cfg));
            Path cache = Path.of(args[2]);
            if ("lookup".equals(args[1])) {
                Thread.startVirtualThread(() -> expire(cache));
                lookup(in);
            } else download(cfg, JSONUtil.parseObj(in.readLine()), cache);
            System.exit(0);
        } catch (Throwable ex) {
            emit(0, "error", message(ex));
            System.exit(1);
        }
    }

    private static void lookup(BufferedReader in) throws IOException {
        var client = HttpClientContext.get();
        var sources = SourceUtils.getSearchableSources();
        for (Source source : sources) {
            source.config.setSearchLimit(20);
            source.config.setCfBypass(null);
        }
        // Serialize access to mutable parser rules. Keep stdin responsive during network I/O.
        var executor = Executors.newSingleThreadExecutor();
        Future<?> active = null;
        int current = 0;
        String line;
        while ((line = in.readLine()) != null) {
            var req = JSONUtil.parseObj(line);
            int seq = req.getInt("seq", 0);
            String action = req.getStr("action", "");
            if (action.equals("stop") && seq != current) continue;
            if (active != null && active.cancel(true)) client.dispatcher().cancelAll();
            if (action.equals("stop")) continue;
            current = seq;
            active = executor.submit(() -> {
                try {
                    switch (action) {
                        case "search" -> search(req.getStr("query","").strip(), sources, seq);
                        case "preview" -> preview(req.getStr("url",""), seq);
                        case "check" -> emit(seq, "checked", sources.size());
                        default -> throw new IllegalArgumentException("未知操作");
                    }
                } catch (Exception ex) {
                    emit(seq, "error", message(ex));
                }
            });
        }
        executor.shutdownNow();
        client.dispatcher().cancelAll();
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

    private static void search(String query, List<Source> sources, int seq) throws Exception {
        if (query.isBlank() || query.length() > 100) throw new IllegalArgumentException("请输入 1 到 100 字的书名或作者。");
        // Return early matches immediately, even if another site is unavailable.
        var pool = Executors.newFixedThreadPool(6);
        try {
            var tasks = new ExecutorCompletionService<List<SearchResult>>(pool);
            for (Source source : sources) tasks.submit(() -> {
                var items = new SearchParser(source.config).parse(query);
                return items.stream().filter(b -> matches(source.rule, b.getUrl())).limit(20).toList();
            });
            int hits = 0;
            for (int n=1; n<=sources.size(); n++) {
                List<SearchResult> items;
                try { items = tasks.take().get(); }
                catch (ExecutionException e) { items = List.of(); }
                if (!items.isEmpty()) hits++;
                emit(seq, "results", Map.of("checked", n, "total", sources.size(), "hits", hits, "items", items));
            }
        } finally { pool.shutdownNow(); }
        emit(seq, "searched", sources.size());
    }

    // Some sources intermittently time out loading the same book page.
    private static <T> T readPage(Callable<T> action) throws Exception {
        try { return action.call(); }
        catch (java.io.InterruptedIOException | java.net.SocketException transientFailure) {
            Thread.sleep(1100);
            return action.call();
        }
    }

    private static Rule sourceFor(String url) {
        return SourceUtils.getActivatedRules().stream().filter(r -> matches(r,url)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("未匹配到内置书源，请输入书名搜索，或粘贴支持的书籍详情页链接。"));
    }

    static void preview(String url, int seq) throws Exception {
        var rule = sourceFor(url);
        var cfg = AppConfigLoader.loadConfig();
        cfg.setCfBypass(null);
        cfg.setSourceId(rule.getId());
        // TocParser interpolates a book ID into the cached rule. Restore it even on cancellation.
        var toc = rule.getToc();
        String base = toc.getBaseUri();
        var chapters = readPage(() -> {
            try { return new TocParser(cfg).parseAll(url); }
            finally { toc.setBaseUri(base); }
        });
        if (chapters.isEmpty()) throw new IllegalArgumentException("此书源没有返回目录，请换一个书源重试。");
        var meta = readPage(() -> new BookParser(cfg).parse(url));
        if (Thread.interrupted()) throw new InterruptedException();
        // Only the summary crosses the WebView bridge. The host moves this file at enqueue time.
        Files.writeString(snapshot, JSONUtil.toJsonStr(Map.of("meta", meta, "chapters", chapters)));
        emit(seq, "preview", Map.of("title", meta.getBookName(), "author", meta.getAuthor(),
            "source", rule.getName(), "url",url, "count",chapters.size(),
            "titles",chapters.stream().limit(8).map(Chapter::getTitle).toList(),
            "intro", Objects.toString(meta.getIntro(),"")));
    }

    private static String key(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void expire(Path root) {
        // Visit only the single level of book directories we own, never follow links.
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        var cutoff = Instant.now().minus(lifetime);
        try (var books = Files.newDirectoryStream(root)) {
            for (var book : books) {
                if (!book.getFileName().toString().matches("[a-f0-9]{64}") ||
                    !Files.isDirectory(book, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var files = Files.newDirectoryStream(book)) {
                    for (var f : files) {
                        if (f.getFileName().toString().matches("[a-f0-9]{64}\\.(chapter|part)") &&
                            Files.getLastModifiedTime(f, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff))
                            Files.deleteIfExists(f);
                    }
                } catch (IOException ignored) { continue; }
                try { Files.delete(book); } catch (IOException ignored) { /* non-empty */ }
            }
        } catch (IOException ignored) { /* Cache maintenance is optional. */ }
    }

    private static Chapter cached(Path path) {
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.getLastModifiedTime(path).toInstant().isBefore(Instant.now().minus(lifetime))) return null;
            var entry = JSONUtil.parseObj(Files.readString(path));
            String content = entry.getStr("content","");
            if (!content.isBlank()) return Chapter.builder().title(entry.getStr("title")).content(content).build();
        } catch (IOException | RuntimeException ignored) { /* Treat an unreadable entry as a miss. */ }
        return null;
    }

    private static void store(Path path, Chapter chapter) {
        Path part = path.resolveSibling(path.getFileName().toString().replace(".chapter",".part"));
        try {
            Files.createDirectories(path.getParent());
            Files.deleteIfExists(part);
            Files.writeString(part, JSONUtil.toJsonStr(chapter), StandardOpenOption.CREATE_NEW);
            Files.move(part, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) { /* A broken cache must not prevent exporting the book. */ }
    }

    private static boolean render(ChapterParser parser, Chapter chapter, int number, String format,
                                  Path tmp, Path cache, int retries, int delay) throws Exception {
        // The upstream renderer changes the chapter in place and produces format-specific markup.
        Path path = cache.resolve(key("v1\n" + format + "\n" + number + "\n" + chapter.getUrl() + "\n" + chapter.getTitle()) + ".chapter");
        Chapter rendered = cached(path);
        if (rendered == null) {
            for (int attempt = 0; attempt <= retries; attempt++) {
                if (attempt > 0) Thread.sleep(Math.min(30000L, (long)delay << Math.min(10,attempt-1)));
                var fresh = Chapter.builder().order(chapter.getOrder()).url(chapter.getUrl()).title(chapter.getTitle()).build();
                rendered = parser.parse(fresh);
                if (rendered != null && rendered.getContent() != null && !rendered.getContent().isBlank()) break;
                if (attempt == retries) return false;
            }
            store(path, rendered);
        }
        String title = FileUtils.sanitizeFileName(Objects.toString(rendered.getTitle(),"章节"));
        if (title.length() > 55) title = title.substring(0,55);
        String ext = "txt".equals(format) ? ".txt" : ".html";
        Files.writeString(tmp.resolve(number+"_"+title+ext), rendered.getContent(), StandardCharsets.UTF_8);
        return true;
    }

    static void download(AppConfig cfg, JSONObject req, Path root) throws Exception {
        String url = req.getStr("url","");
        var rule = sourceFor(url);
        cfg.setSourceId(rule.getId());
        var saved = JSONUtil.parseObj(Files.readString(snapshot));
        var meta = saved.getJSONObject("meta").toBean(Rule.Book.class);
        var chapters = saved.getJSONArray("chapters");
        int start = req.getInt("start",0), end = req.getInt("end",0);
        String format = req.getStr("format","");
        if (!url.equals(meta.getUrl()) || !formats.contains(format) || start < 1 || end < start || end > chapters.size())
            throw new IllegalArgumentException("书籍、格式或章节范围无效，请重新预览。");
        cfg.setExtName(format);
        BookContext.set(meta);
        Path tmp = Files.createDirectory(Path.of("chapters").toAbsolutePath());
        Path cache = root.resolve(key(url));
        var parser = new ChapterParser(cfg);
        // ChapterParser exits the JVM when enableRetry=0. With maxRetries=0 it returns
        // null on failure instead, so there is exactly one retry loop, including empty results.
        int retries = cfg.getEnableRetry() == 1 ? Math.max(0,cfg.getMaxRetries()) : 0;
        int delay = Math.max(500, cfg.getRetryMinInterval());
        // ChapterFilter constructs another Source during rendering and would otherwise
        // restore the per-site retry count. This rule lives only in this download JVM.
        if (rule.getCrawl() != null) rule.getCrawl().setMaxAttempts(null);
        cfg.setEnableRetry(1);
        cfg.setMaxRetries(0);
        int concurrency = cfg.getConcurrency();
        int limit = concurrency <= 0 ? 4 : Math.min(4,concurrency);
        int total = end-start+1;
        List<Integer> missing = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(limit)) {
            var tasks = new ExecutorCompletionService<Integer>(pool);
            for (int i=start; i<=end; i++) {
                final int number = i;
                var row = chapters.getJSONObject(i-1);
                Chapter c = Chapter.builder().title(row.getStr("title")).url(row.getStr("url")).order(number).build();
                tasks.submit(() -> render(parser,c,number,format,tmp,cache,retries,delay) ? 0 : number);
            }
            for (int n=1; n<=total; n++) {
                int failed;
                try { failed = tasks.take().get(); }
                catch (ExecutionException e) {
                    pool.shutdownNow();
                    throw new IOException("无法写入章节文件",e.getCause());
                }
                if (failed != 0) missing.add(failed);
                emit(0,"progress", Map.of("done",n,"total",total,"failed",missing.size()));
            }
        }
        if (!missing.isEmpty()) {
            Collections.sort(missing);
            emit(0, "missing", missing);
            if (missing.size() == total) throw new IllegalArgumentException("全部章节读取失败，请更换书源或稍后重试。");
            if (!req.getBool("skipFailed",false))
                throw new IllegalArgumentException("部分章节读取失败，未生成文件。重新预览后可复用已缓存章节。");
        }
        new CrawlerPostHandler(cfg).handle(tmp.toFile());
        try (var files = Files.list(tmp.getParent())) {
            Path result = files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith("."+format))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("生成文件失败，请尝试其他格式。"));
            if (Files.size(result) == 0) throw new IllegalArgumentException("输出文件为空。");
            emit(0,"complete",result.getFileName().toString());
        }
    }
}
