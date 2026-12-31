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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class NovelWorker {
    private static final int SEARCH_LIMIT = 100;
    private static final PrintStream pipe = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    private static final Set<String> formats = Set.of("txt", "epub", "pdf");
    private static final Path snapshot = Path.of("preview.json");
    private static final Duration lifetime = Duration.ofDays(7);
    private static final long EXPIRE_INTERVAL_MS = Duration.ofHours(6).toMillis();
    private static final AtomicLong lastExpireMs = new AtomicLong(0L);

    private static void emit(int seq, String type, Object data) {
        pipe.println(JSONUtil.toJsonStr(Map.of("seq",seq, "type",type, "data",data)));
    }

    // Upstream parsers sometimes turn exceptions into empty results. Capture transport
    // failures on the thread of each synchronous call, without retaining response bodies.
    private static final ThreadLocal<String> issue = new ThreadLocal<>();
    private static final String parseError = "页面内容与书源规则不匹配，请尝试其他书源。";

    static String httpError(int status) {
        return switch (status) {
            case 403 -> "HTTP 403，书源拒绝访问，请更换书源。";
            case 404 -> "HTTP 404，页面不存在，请检查链接或重新搜索。";
            case 429 -> "HTTP 429，访问过于频繁，请稍后再试。";
            default -> "HTTP " + status + "，书源响应异常，请稍后重试或换源。";
        };
    }

    static String message(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof javax.net.ssl.SSLException || cause instanceof java.security.cert.CertificateException)
                return "证书或 TLS 连接异常，请检查系统时间或换源。";
            if (cause instanceof InterruptedIOException) return "连接书源超时，请稍后重试或换源。";
            if (cause instanceof java.net.UnknownHostException) return "域名解析失败，请检查网络或换源。";
            if (cause instanceof java.net.SocketException) return "连接中断，请检查网络或稍后重试。";
            if (cause instanceof FileSystemException) return "写入或读取文件失败，请检查磁盘空间和目录权限。";
        }
        String reason = ex.getMessage();
        if (ex instanceof IllegalArgumentException && reason != null && reason.length() <= 90 && !reason.contains("<")) return reason;
        return ex instanceof IOException ? "数据读取失败，请检查网络和磁盘空间。" : parseError;
    }

    static okhttp3.OkHttpClient withDiagnostics(okhttp3.OkHttpClient client) {
        return client.newBuilder().addInterceptor(chain -> {
            okhttp3.Response response;
            try { response = chain.proceed(chain.request()); }
            catch (IOException error) { issue.set(message(error)); throw error; }
            if (response.isSuccessful()) return response;
            String reason = httpError(response.code());
            response.close();
            issue.set(reason);
            throw new IOException(reason);
        }).build();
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
            HttpClientContext.set(withDiagnostics(OkHttpClientFactory.create(cfg)));
            Path cache = Path.of(args[2]);
            if ("lookup".equals(args[1])) {
                maybeExpire(cache);
                lookup(in, cache);
            } else download(cfg, JSONUtil.parseObj(in.readLine()), cache);
            System.exit(0);
        } catch (Throwable ex) {
            emit(0, "error", message(ex));
            System.exit(1);
        }
    }

    private static void maybeExpire(Path cache) {
        long now = System.currentTimeMillis();
        long prev = lastExpireMs.get();
        if (now - prev >= EXPIRE_INTERVAL_MS && lastExpireMs.compareAndSet(prev, now)) {
            Thread.startVirtualThread(() -> expire(cache));
        }
    }

    private static void lookup(BufferedReader in, Path cache) throws IOException {
        var client = HttpClientContext.get();
        var sources = SourceUtils.getSearchableSources();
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
            maybeExpire(cache);
            if (active != null && active.cancel(true)) client.dispatcher().cancelAll();
            if (action.equals("stop")) continue;
            current = seq;
            active = executor.submit(() -> {
                try {
                    issue.remove();
                    switch (action) {
                        case "search" -> search(req, sources, seq);
                        case "preview" -> preview(req.getStr("url",""), seq);
                        case "check" -> emit(seq, "checked", sources.size());
                        default -> throw new IllegalArgumentException("未知操作");
                    }
                } catch (Exception ex) {
                    emit(seq, "error", issue.get() == null ? message(ex) : issue.get());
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

    private static final long CHECK_NS = TimeUnit.SECONDS.toNanos(6);
    private static final long SOURCE_CHECK_NS = TimeUnit.SECONDS.toNanos(12);
    private record Candidates(Source source, List<SearchResult> rows, String error) {}
    private record Edition(Path file, Map<String,Object> summary) {}
    // The lookup JVM owns its working directory. Only an explicit preview writes preview.json.
    private static final Map<String, Edition> editions = new ConcurrentHashMap<>();

    private static Candidates candidates(Source source, String query) {
        issue.remove();
        try {
            source.config.setSearchLimit(SEARCH_LIMIT);
            source.config.setCfBypass(null);
            var seen = new HashSet<String>();
            var rows = new SearchParser(source.config).parse(query).stream()
                .filter(b -> matches(source.rule, b.getUrl()) && seen.add(b.getUrl()))
                .limit(SEARCH_LIMIT)
                .sorted(Comparator.comparing(b -> !(query.equalsIgnoreCase(b.getBookName())
                    || query.equalsIgnoreCase(b.getAuthor())))).toList();
            return new Candidates(source, rows, issue.get());
        } catch (Exception ex) {
            return new Candidates(source, List.of(), Objects.requireNonNullElse(issue.get(), parseError));
        }
    }

    static void search(JSONObject req, List<Source> all, int seq) throws Exception {
        String query = req.getStr("query","").strip();
        var disabled = req.getJSONArray("disabled");
        var sources = all.stream().filter(s -> disabled == null || !disabled.contains(s.rule.getUrl())).toList();
        if (sources.isEmpty()) throw new IllegalArgumentException("没有启用的搜索书源，请在运行状态页勾选书源。");
        if (query.isBlank() || query.length() > 100) throw new IllegalArgumentException("请输入 1 到 100 字的书名或作者。");
        for (var edition : editions.values()) {
            try { Files.deleteIfExists(edition.file()); }
            catch (IOException ignored) { /* The host also removes the lookup directory at exit. */ }
        }
        editions.clear();
        var progress = new SearchProgress(seq, sources.size());
        try (var pool = Executors.newFixedThreadPool(6);
             var checks = Executors.newFixedThreadPool(5);
             var timer = Executors.newSingleThreadScheduledExecutor()) {
            try {
                var tasks = sources.stream().map(source ->
                    CompletableFuture.supplyAsync(() -> candidates(source, query), pool)
                        .thenAcceptAsync(batch -> progress.check(batch, timer), checks)
                ).toArray(CompletableFuture<?>[]::new);
                CompletableFuture.allOf(tasks).get();
            } finally {
                timer.shutdownNow();
                pool.shutdownNow();
                checks.shutdownNow();
            }
        }
        emit(seq, "searched", sources.size());
    }

    private static final class SearchProgress {
        private final int seq, total;
        private int checked;

        SearchProgress(int seq, int total) { this.seq = seq; this.total = total; }

        private synchronized void report(Source source, List<SearchResult> items, String error, int rejected, int skipped) {
            if (items.isEmpty()) checked++;
            emit(seq, "results", new JSONObject().set("source",source.rule.getName()).set("items",items)
                .set("checked",checked).set("total",total).set("issue",error)
                .set("rejected",rejected).set("skipped",skipped));
        }

        // One task per source: its parsers share a mutable rule.
        void check(Candidates batch, ScheduledExecutorService timer) {
            long until = System.nanoTime() + SOURCE_CHECK_NS;
            int rejected = 0, skipped = 0;
            String error = batch.error();
            for (int i = 0; i < batch.rows().size(); i++) {
                if (timer.isShutdown()) return;
                long now = System.nanoTime();
                if (now - until >= 0 || httpError(429).equals(error)) {
                    skipped = batch.rows().size() - i;
                    break;
                }
                var row = batch.rows().get(i);
                long deadline = now + Math.min(CHECK_NS, until - now);
                try {
                    editions.put(row.getUrl(), checkEdition(batch.source(), row.getUrl(), deadline, timer));
                } catch (Exception ex) {
                    if (httpError(429).equals(ex.getMessage())) error = ex.getMessage();
                    rejected++;
                    continue;
                }
                report(batch.source(), List.of(row), null, 0, 0);
            }
            report(batch.source(), List.of(), error, rejected, skipped);
        }
    }

    private static Edition checkEdition(Source source, String url, long deadline, ScheduledExecutorService timer) throws Exception {
        var client = HttpClientContext.get();
        // TocParser uses child threads and overrides OkHttp's call timeout. Bound the entire
        // preview, including all pagination requests, without cancelling other sites.
        var calls = ConcurrentHashMap.<okhttp3.Call>newKeySet();
        var alarm = timer.schedule(() -> calls.forEach(okhttp3.Call::cancel),
            deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        var builder = client.newBuilder();
        var failure = new AtomicReference<IOException>();
        // Most sources put the directory and the book details on the same page.
        // Replay that one response within this check instead of making a second GET.
        var detail = new AtomicReference<okhttp3.Response>();
        builder.interceptors().add(0, chain -> {
            calls.add(chain.call());
            if (timer.isShutdown() || System.nanoTime() - deadline >= 0) throw new InterruptedIOException();
            try {
                if (!chain.request().url().toString().equals(url)) return chain.proceed(chain.request());
                var saved = detail.getAndSet(null);
                if (saved != null) return saved;
                var response = chain.proceed(chain.request());
                try {
                    var copy = response.peekBody(5L * 1024 * 1024);
                    if (copy.contentLength() < 5L * 1024 * 1024) detail.set(response.newBuilder().body(copy).build());
                    return response;
                } catch (IOException ex) {
                    response.close();
                    throw ex;
                }
            } catch (IOException ex) {
                failure.compareAndSet(null, ex);
                throw ex;
            }
        });
        HttpClientContext.set(builder.build());
        issue.remove();
        try {
            var rule = source.rule;
            var chapters = readToc(source.config, rule, url);
            if (failure.get() != null) throw failure.get();
            if (chapters.isEmpty() || timer.isShutdown() || System.nanoTime() - deadline >= 0)
                throw new IllegalArgumentException(parseError);
            // BookParser's needProxy branch keeps the original cover URL and skips
            // external cover searches. It does not configure a network proxy.
            boolean previous = rule.isNeedProxy();
            Rule.Book meta;
            try {
                rule.setNeedProxy(true);
                meta = new BookParser(source.config).parse(url);
            } finally { rule.setNeedProxy(previous); }
            if (timer.isShutdown() || System.nanoTime() - deadline >= 0) throw new InterruptedIOException();
            return saveEdition(Path.of("edition-" + key(url) + ".json"), rule, url, meta, chapters);
        } finally {
            alarm.cancel(false);
            HttpClientContext.set(client);
        }
    }

    // Some sources intermittently time out loading the same book page.
    private static <T> T readPage(Callable<T> action) throws Exception {
        try { return action.call(); }
        catch (java.io.InterruptedIOException | java.net.SocketException transientFailure) {
            Thread.sleep(1100);
            issue.remove();
            return action.call();
        }
    }

    private static Rule sourceFor(String url) {
        return SourceUtils.getActivatedRules().stream().filter(r -> matches(r,url)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("未匹配到内置书源，请输入书名搜索，或粘贴支持的书籍详情页链接。"));
    }

    private static List<Chapter> readToc(AppConfig cfg, Rule rule, String url) {
        // TocParser interpolates a book ID into the cached rule. Restore it even on cancellation.
        var toc = rule.getToc();
        String base = toc.getBaseUri();
        try { return new TocParser(cfg).parseAll(url); }
        finally { toc.setBaseUri(base); }
    }

    private static Edition saveEdition(Path path, Rule rule, String url, Rule.Book meta, List<Chapter> chapters) throws IOException {
        Files.writeString(path, JSONUtil.toJsonStr(Map.of("meta", meta, "chapters", chapters)));
        return new Edition(path, Map.of("title", meta.getBookName(), "author", meta.getAuthor(),
            "source", rule.getName(), "url",url, "count",chapters.size(),
            "titles",chapters.stream().limit(8).map(Chapter::getTitle).toList(),
            "intro", Objects.toString(meta.getIntro(),"")));
    }

    static void preview(String url, int seq) throws Exception {
        var rule = sourceFor(url);
        var edition = editions.get(url);
        if (edition != null && Files.isRegularFile(edition.file())) {
            Files.copy(edition.file(), snapshot, StandardCopyOption.REPLACE_EXISTING);
        } else {
            var cfg = AppConfigLoader.loadConfig();
            cfg.setCfBypass(null);
            cfg.setSourceId(rule.getId());
            var chapters = readPage(() -> readToc(cfg, rule, url));
            if (chapters.isEmpty()) throw new IllegalArgumentException("未解析到目录，书源规则可能已失效，请换源。");
            var meta = readPage(() -> new BookParser(cfg).parse(url));
            if (Thread.interrupted()) throw new InterruptedException();
            edition = saveEdition(snapshot, rule, url, meta, chapters);
        }
        emit(seq, "preview", edition.summary());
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
                if (attempt > 0) {
                    String prevError = issue.get();
                    long base = prevError != null && prevError.startsWith("HTTP 429") ? Math.max(1000L, delay) : (long) delay;
                    Thread.sleep(Math.min(30000L, base << Math.min(10, attempt - 1)));
                }
                var fresh = Chapter.builder().order(chapter.getOrder()).url(chapter.getUrl()).title(chapter.getTitle()).build();
                issue.remove();
                rendered = parser.parse(fresh);
                if (rendered != null && rendered.getContent() != null && !rendered.getContent().isBlank()) break;
                String err = issue.get();
                if (attempt == retries || (err != null && err.startsWith("HTTP 4") && !err.startsWith("HTTP 429"))) return false;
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
        var failures = new ConcurrentHashMap<Integer,String>();
        try (var pool = Executors.newFixedThreadPool(limit)) {
            var tasks = new ExecutorCompletionService<Integer>(pool);
            for (int i=start; i<=end; i++) {
                final int number = i;
                var row = chapters.getJSONObject(i-1);
                Chapter c = Chapter.builder().title(row.getStr("title")).url(row.getStr("url")).order(number).build();
                tasks.submit(() -> {
                    if (render(parser,c,number,format,tmp,cache,retries,delay)) return 0;
                    failures.put(number, Objects.toString(issue.get(),parseError));
                    return number;
                });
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
            String reason = "第 " + missing.get(0) + " 章：" + failures.get(missing.get(0));
            emit(0, "diagnosis", reason);
            if (missing.size() == total) throw new IllegalArgumentException("全部章节读取失败。" + reason);
            if (!req.getBool("skipFailed",false))
                throw new IllegalArgumentException("部分章节读取失败，未生成文件。" + reason);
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
