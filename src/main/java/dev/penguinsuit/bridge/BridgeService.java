package dev.penguinsuit.bridge;

import com.huhobot.penguin.PenguinServerMod;
import com.huhobot.penguin.config.PenguinConfig;
import dev.errnick.chatremastered.tcp.ImageTcpServer;
import dev.penguinsuit.PenguinSuit;
import dev.penguinsuit.config.BridgeConfig;
import dev.penguinsuit.media.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

public final class BridgeService implements AutoCloseable {
    private final MinecraftServer server;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService maintenance;
    private final OwnedMediaIndex owned;
    private final ClientCleanup clients;
    private int ticks;
    private final Admission admission = new Admission();
    private final MediaFetcher fetcher = new MediaFetcher();
    private final AtomicLong accepted = new AtomicLong(), duplicate = new AtomicLong(), failed = new AtomicLong();
    private volatile BridgeConfig config;
    private volatile boolean active = true;
    // A disable/re-enable cycle must not revive work that was waiting for a slot, download or server tick.
    private volatile Object inboundEpoch = new Object();
    private volatile long nextCleanup;
    private long reportedFailures, nextWarning;

    public BridgeService(MinecraftServer server, BridgeConfig config, Path stateFile) throws IOException {
        this.server = server; this.config = config;
        clients = new ClientCleanup(stateFile.resolveSibling("client-cleanup.json"));
        try { clients.load(); } catch (IOException ex) { PenguinSuit.LOG.warn("[media] Client cleanup journal could not be loaded"); }
        owned = new OwnedMediaIndex(stateFile, new VerifiedDiskCache(server.getServerDirectory().resolve("srvcashe"), new OwnedMediaIndex.Cache() {
            public void store(String id, byte[] bytes) { ImageTcpServer.storeBytes(id, bytes); }
            public void delete(String id) { ImageTcpServer.deleteImage(id); }
        }), System::currentTimeMillis, id -> {});
        workers = new ThreadPoolExecutor(config.workerThreads, config.workerThreads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(config.queueCapacity), factory("penguin-media-worker"), new ThreadPoolExecutor.AbortPolicy());
        maintenance = Executors.newSingleThreadScheduledExecutor(factory("penguin-media-cache"));
        maintenance.scheduleWithFixedDelay(this::saveClients,5,5,TimeUnit.SECONDS);
        maintenance.scheduleWithFixedDelay(() -> {
            if (!active) return;
            try {
                long now=System.currentTimeMillis();if(now<nextCleanup)return;nextCleanup=now+this.config.media.cacheCleanupSeconds*1000L;
                owned.maintain(this.config, now);
                long failures = owned.failures();
                if (failures != reportedFailures && now >= nextWarning) {
                    PenguinSuit.LOG.warn("[media] {} cache deletion attempts failed; retained for retry", failures-reportedFailures);
                    reportedFailures = failures; nextWarning = now + 300_000L;
                }
            } catch (Exception e) { PenguinSuit.LOG.warn("Bridge cache maintenance failed: {}", e.getClass().getSimpleName()); }
        }, 5, 1, TimeUnit.SECONDS);
    }
    private static ThreadFactory factory(String name) {
        return task -> { Thread thread = new Thread(task, name); thread.setDaemon(true); return thread; };
    }

    public boolean accept(MessageSnapshot message, String filtered, PenguinConfig sourceConfig, Object sourceHandler) {
        Object epoch = inboundEpoch;
        BridgeConfig cfg = config;
        if (!active || !cfg.enabled || !cfg.forwarding.qqImages || !dev.penguinsuit.config.RuntimeSettings.incoming(message.group(),message.user(),!message.media().isEmpty()) || cfg.blockedGroups.contains(message.group()) || cfg.blockedUsers.contains(message.user())) return false;
        ChatBackend.Limits limits = ChatBackend.limits();
        if (limits == null || limits.maxImages() < 1 || limits.maxBytes() < 1) return false;
        var emojiImages=cfg.forwarding.qqImages&&cfg.qqEmojiImagesEnabled&&!cfg.media.emojiMode.equals("TEXT")?message.emojis().images(filtered):List.<java.net.URI>of();
        var resolution = AttachmentResolver.resolve(message.media(),emojiImages, Math.min(cfg.maxImagesPerMessage, limits.maxImages()));
        if (resolution.images().isEmpty()) return false;
        if (!authorized(message, sourceConfig, sourceHandler)) return false;
        // This is the existing Penguin formatter, with the filtered content and frozen attachment metadata.
        String fallback = PenguinServerMod.INSTANCE.formatGroupMessage(message.name(), message.filteredMessage(QqChatStyle.wire(filtered)));
        String caption = bounded(AttachmentResolver.cleanCaption(filtered), 8192);
        String sender = MediaSenderFormat.format(sourceConfig.getChatFromGroup(), message.name());
        String key = message.id().isBlank() ? UUID.randomUUID().toString() : message.key();
        long now=queueClock();
        var result = admission.submit(key, message.user(), message.group(), now, cfg, slot -> {
            workers.execute(() -> {
                boolean preparing=false;
                try {
                    while(active && epoch == inboundEpoch){
                        long remaining=slot-queueClock();
                        if(remaining<=0)break;
                        TimeUnit.MILLISECONDS.sleep(Math.min(250,remaining));
                    }
                    if(!active || epoch != inboundEpoch)return;
                    preparing=true;
                    process(message,fallback,sender,caption,sourceConfig,sourceHandler,cfg,limits,resolution,epoch,
                            ()->admission.complete(key,queueClock()));
                } catch(InterruptedException e){Thread.currentThread().interrupt();}
                finally{if(!preparing)admission.complete(key,queueClock());}
            });
            if(slot>now&&dev.penguinsuit.config.BridgeLog.detailed("media"))PenguinSuit.LOG.info("[media] QQ->MC queued sender=<{}> delayMs={} queuedTasks={}",
                    MediaDeliveryLog.safeSender(sender),slot-now,workers.getQueue().size());
        });
        if (result == Admission.Result.ACCEPTED) accepted.incrementAndGet();
        if (result == Admission.Result.DUPLICATE) duplicate.incrementAndGet();
        if (result == Admission.Result.PASS)PenguinSuit.LOG.warn("[media] QQ->MC text-fallback sender=<{}> reason=queue_full_or_stopping pending={}",
                MediaDeliveryLog.safeSender(sender),admission.pending());
        return result != Admission.Result.PASS;
    }
    private static long queueClock(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}

    private void process(MessageSnapshot message, String fallback, String sender, String caption, PenguinConfig sourceConfig,
                         Object sourceHandler, BridgeConfig cfg, ChatBackend.Limits limits, AttachmentResolver.Resolution resolution,Object epoch,Runnable completed) {
        boolean publicationQueued=false;
        try {
        var result = MediaPreparation.prepare(resolution.images(), resolution.omitted(),
                () -> epoch == inboundEpoch && authorized(message, sourceConfig, sourceHandler), uri -> {
                byte[] input = message.emojis().faces().stream().anyMatch(f -> uri.equals(f.source()))
                        ? dev.penguinsuit.emoji.QqEmojiMedia.fetch(uri, fetcher, cfg, cfg.maxDownloadBytes,
                                limits.gifEnabled() && cfg.media.emojiMode.equals("ANIMATED"), limits.gifDimension())
                        : fetcher.fetch(uri, cfg, cfg.maxDownloadBytes);
                if (epoch != inboundEpoch) throw new MediaException("cancelled");
                var prepared = IncomingMedia.prepare(input, cfg, limits.gifEnabled(), limits.gifDimension(), limits.maxBytes());
                var data = prepared.bytes();
                var info = prepared.info();
                if (input != data && dev.penguinsuit.config.BridgeLog.detailed("media"))
                    PenguinSuit.LOG.info("[media] converted bytes={} -> {} dimensions={}x{} frames={}",
                            input.length, data.length, info.width(), info.height(), info.frames());
                if (!active || epoch != inboundEpoch || Thread.currentThread().isInterrupted()) throw new MediaException("cancelled");
                String id = owned.store(data, cfg);
                return new ChatBackend.Prepared(id, info.width(), info.height());
            }, this::cleanup, e -> {
                if (!active || epoch != inboundEpoch) return;
                failed.incrementAndGet();
                // Never print URLs, QQ IDs, signed query strings or exception messages from HTTP libraries.
                String reason = e instanceof MediaException media ? media.diagnostic() : e.getClass().getSimpleName();
                PenguinSuit.LOG.warn("QQ media could not be prepared: {}", reason);
                if (e instanceof LinkageError) PenguinSuit.LOG.warn(
                        "Image runtime unavailable; preserving text fallback. On headless Linux, restart Java with -Djava.awt.headless=true before -jar.");
            });
        if (result.cancelled()) return;
        List<ChatBackend.Prepared> ready = result.images();
        int emojiStart=AttachmentResolver.resolve(message.media(),Math.min(cfg.maxImagesPerMessage,limits.maxImages())).images().size();
        Set<Integer> successfulEmojis=new HashSet<>();
        for(int i:result.sourceIndices())if(i>=emojiStart)successfulEmojis.add(i-emojiStart);
        int failureCount = result.failures();
        try { server.execute(() -> {
            try {
                if (epoch != inboundEpoch) cleanupLater(ready);
                else deliver(message, fallback, sender, caption, sourceConfig, sourceHandler, ready, failureCount,successfulEmojis);
            }
            finally { try{owned.deliveryComplete(ready.stream().map(ChatBackend.Prepared::id).toList(), cfg.cacheDeliveryGraceSeconds);}finally{completed.run();} }
        }); publicationQueued=true; }
        catch (RejectedExecutionException e) { cleanup(ready); }
        }finally{if(!publicationQueued)completed.run();}
    }

    private boolean authorized(MessageSnapshot message, PenguinConfig sourceConfig, Object sourceHandler) {
        var penguin = PenguinServerMod.INSTANCE;
        var cfg = penguin.getConfig();
        // RuntimeSettings allows native Penguin passthrough while disabled. Bridge work must stop.
        return enabled() && dev.penguinsuit.config.RuntimeSettings.incoming(message.group(),message.user(),!message.media().isEmpty()) && penguin.getServer() == server && cfg == sourceConfig && penguin.getCommandHandler() == sourceHandler
                && cfg.getChatPostChat() && (cfg.getBotGroups().isEmpty() || cfg.getBotGroups().contains(message.group()))
                && penguin.getState().isFullForwarding(message.group());
    }

    private void deliver(MessageSnapshot message, String fallback, String sender, String caption, PenguinConfig sourceConfig,
                         Object sourceHandler, List<ChatBackend.Prepared> ready, int failures,Set<Integer> successfulEmojis) {
        if (!authorized(message, sourceConfig, sourceHandler)) {
            cleanupLater(ready);
            return;
        }
        if(!config.forwarding.qqImages){
            cleanupLater(ready);
            PenguinSuit.deliverIncomingText(message, caption, sourceConfig, sourceHandler);
            return;
        }
        final String fallbackBody=message.link()==null?"":QqChatStyle.wire(caption);
        String groupId = ready.size() > 1 ? ChatBackend.newGroupId() : "";
        dev.penguinsuit.mention.MentionService.Incoming mention = message.mention();
        var mentionService = PenguinSuit.mentions();
        if (mention != null) {
            try {
                if (mentionService == null) throw new dev.penguinsuit.mention.MemberDirectory.Invalid("提及服务已关闭");
                mention = mentionService.revalidate(mention);
                fallback = mentionService.incomingComponent(message,mention,message.mediaFallbackSuffix()).getString();
                caption = AttachmentResolver.cleanCaption(QqChatStyle.wire(mention.rendered()));
            } catch (dev.penguinsuit.mention.MemberDirectory.Invalid e) {
                if (mentionService != null) mentionService.incomingFailure(message,e.getMessage());
                cleanupLater(ready); return;
            }
        }
        final var renderedMention = mention;
        String mediaCaption=message.emojis().caption(mention==null?null:mention.rendered(),caption,successfulEmojis);
        var replies=PenguinSuit.replies();
        boolean replyEnabled=replies!=null&&replies.enabled()&&mentionService!=null&&mentionService.isScope(message.group());
        final dev.penguinsuit.reply.ReplyService.Inbound inbound;
        try{inbound=replyEnabled?replies.prepareIncoming(message,caption,ready.stream().map(ChatBackend.Prepared::id).toList()):null;}
        catch(dev.penguinsuit.mention.MemberDirectory.Invalid|dev.penguinsuit.reply.ReplyLedger.Invalid e){
            if(mentionService!=null)mentionService.incomingFailure(message,e.getMessage());cleanupLater(ready);return;
        }
        if(replyEnabled&&inbound==null){cleanupLater(ready);return;}
        if(inbound!=null){
            String body=QqChatStyle.wire(inbound.rendered());
            String original=mention==null?QqChatStyle.wire(caption):QqChatStyle.wire(mention.rendered());
            if(!mediaCaption.equals(caption)&&!original.isEmpty()&&body.endsWith(original))body=body.substring(0,body.length()-original.length())
                    +(QqChatStyle.wire(mediaCaption));
            caption=dev.penguinsuit.reply.HiddenReplyId.decorate(body,inbound.entry().id());
        }else caption=QqChatStyle.wire(mediaCaption);
        final String fallbackLine=fallback;
        List<UUID> replyViewers=new ArrayList<>();
        List<DeliveryRouter.Recipient> recipients = new ArrayList<>();
        for (var player : List.copyOf(server.getPlayerList().getPlayers())) recipients.add(new DeliveryRouter.Recipient() {
            public boolean supportsMedia() { return ChatBackend.capable(player); }
            public void text(String text) { String suffix=message.mediaFallbackSuffix()+(text.startsWith(fallbackLine)?text.substring(fallbackLine.length()):"");
                player.sendSystemMessage(inbound!=null?replies.fallback(inbound,message,suffix):renderedMention == null ? message.linkedLine(text,fallbackBody)
                    : mentionService.incomingComponent(message,renderedMention,suffix));if(inbound!=null)replyViewers.add(player.getUUID()); }
            public void image(ChatBackend.Prepared image, String name, String body, String group, int index, int count) {
                if(inbound==null)ChatBackend.image(player, image, name, body, group, index, count);
                else{ChatBackend.image(player,image,name,body,group,index,count,inbound.quote());replyViewers.add(player.getUUID());}
                clients.delivered(player.getUUID(),image.id());
            }
        });
        var summary = DeliveryRouter.deliver(recipients, ready, fallback, sender, caption, groupId, failures, failure ->
                PenguinSuit.LOG.warn("Media delivery failed after {} packet(s): {}",
                        failure.sentImages(), failure.cause().getClass().getSimpleName()));
        MediaDeliveryLog.write(PenguinSuit.LOG, sender, ready.size(), failures, summary);
        if(message.emojis().count()>0)PenguinSuit.LOG.info("[emoji] QQ->MC <{}> faces={} unknown={} imagePackets={} textRecipients={}",
                MediaDeliveryLog.safeSender(sender),message.emojis().count(),message.emojis().unknown(),summary.imagePackets(),summary.textRecipients());
        if(inbound!=null)replies.incomingPublished(inbound,new HashSet<>(replyViewers));
        else if (renderedMention != null && summary.recipients() > summary.failedRecipients()) mentionService.incomingDelivered(renderedMention);
    }
    private void cleanupLater(List<ChatBackend.Prepared> prepared) {
        if (prepared.isEmpty()) return;
        try {
            maintenance.execute(() -> cleanup(prepared));
        } catch (RejectedExecutionException stopping) {
            // Shutdown: leave ownership on disk for the next sweep, never delete on the server thread.
            owned.deliveryComplete(prepared.stream().map(ChatBackend.Prepared::id).toList(), 0);
        }
    }
    private void cleanup(List<ChatBackend.Prepared> prepared) {
        for (var image : prepared) {
            try { owned.delete(image.id()); }
            catch (IOException | RuntimeException | LinkageError e) {
                owned.deliveryComplete(List.of(image.id()), 0);
                PenguinSuit.LOG.warn("Could not clean owned media entry; retaining ownership for retry");
            }
        }
    }
    private void saveClients() {
        try { clients.flush(); }
        catch (IOException e) { PenguinSuit.LOG.warn("[media] Client cleanup journal save failed"); }
    }
    // Poll after handshake. Entries remain pending across disconnects and server restarts.
    private List<String> lastIds = List.of();
    private Set<String> activeIds = Set.of();
    public void tick() {
        if (!active || ++ticks % 10 != 0 || server.getPlayerList().getPlayers().isEmpty()) return;
        if (clients.isEmpty()) return;
        var ids = owned.ids();
        if (ids != lastIds) { activeIds = Set.copyOf(ids); lastIds = ids; }
        for (var player : server.getPlayerList().getPlayers()) {
            if (!ChatBackend.capable(player)) continue;
            var uuid = player.getUUID();
            for (String id : clients.pending(uuid,activeIds,8)) {
                try {
                    if (!ChatBackend.deleted(player,id)) break;
                    clients.sent(uuid,id);
                } catch (RuntimeException failure) { break; }
            }
        }
    }
    public void delete(String id, java.util.function.Consumer<String> result) {
        try {
            workers.execute(() -> {
                String response;
                try { response = owned.delete(id) ? "已删除桥接图片：" + id : "该 ID 不属于桥接缓存。"; }
                catch (IOException e) { response = "删除失败，请检查缓存索引权限。"; }
                String text = response;
                if (active) server.execute(() -> result.accept(text));
            });
        } catch (RejectedExecutionException e) { result.accept("桥接队列已满或正在关闭。"); }
    }
    public void manageCache(String action,java.util.function.Consumer<String> response){
        try{workers.execute(()->{String result;try{
            if(action.equals("preview")){var all=owned.preview(config,false);var expired=owned.preview(config,true);result="桥接缓存 "+owned.ids().size()+" 张 / "+owned.bytes()+" 字节；可清理 "+all.images()+" 张 / "+all.bytes()+" 字节，其中过期 "+expired.images()+" 张；保护中 "+all.protectedImages()+" 张";}
            else result="已清理 "+(action.equals("expired")?owned.expire(config,System.currentTimeMillis()).size():owned.clearUnprotected())+" 张桥接图片（保护中的图片保留）";
        }catch(Exception e){result="缓存操作失败："+e.getClass().getSimpleName();}String text=result;if(active)server.execute(()->response.accept(text));});}
        catch(RejectedExecutionException e){response.accept("媒体队列已满，请稍后重试");}
    }
    public void reconfigure(BridgeConfig next) throws IOException {
        if (next.workerThreads != config.workerThreads || next.queueCapacity != config.queueCapacity)
            throw new IOException("workerThreads/queueCapacity changes require restart");
        config = next;
        if (!next.enabled || !next.forwarding.qqToGame || (!next.forwarding.qqImages && !next.forwarding.qqText)) {
            inboundEpoch = new Object();
            admission.resetSchedule();
        }
        nextCleanup=0;
    }
    public List<String> ids() { return owned.ids(); }
    public boolean enabled(){return active&&config.enabled;}
    public String status() {
        return "26.2 bridge " + (config.enabled ? "enabled" : "disabled") + ", accepted=" + accepted.get()
                + ", duplicate=" + duplicate.get() + ", failedImages=" + failed.get() + ", queued=" + workers.getQueue().size()
                + ", pending="+admission.pending()+", cache=" + owned.ids().size() + " images/" + owned.bytes() + " bytes";
    }
    @Override public void close() {
        active = false; workers.shutdownNow(); maintenance.shutdownNow(); owned.close(); saveClients();
    }
    private static String bounded(String value, int limit) { return value.length() <= limit ? value : value.substring(0, limit); }
}
