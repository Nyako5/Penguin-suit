package dev.penguinsuit.bridge;

import com.huhobot.penguin.qq.GroupMessage;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.*;

/** Navigation metadata travels with this message only, never in the reply text or the image queue. */
public record ShareLink(URI page, Map<String,URI> inlinePages) {
    public ShareLink { inlinePages = Map.copyOf(inlinePages); }
    private record Context(GroupMessage message, ShareLink link) {}
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();
    private static final Pattern URL = Pattern.compile("(?i)https?://[^\\s\\p{Z}<>\"，。！？、【】（）“”‘’；：…《》§]+");
    private static final Pattern FIELD = Pattern.compile("^\\h*([\\w一-龥]{1,24})\\h*[:：]\\h*(.+)$");
    private static final Pattern VIDEO_ID = Pattern.compile("(?:^|[/?&=])((?:BV[0-9a-zA-Z]{10})|(?:av[1-9][0-9]{0,18}))(?=$|[&#?/])");
    private static final Pattern AID = Pattern.compile("(?:^|[?&])(?:aid|avid)=([1-9][0-9]{0,18})(?=$|[&#])");
    private static final Pattern RESOURCE = Pattern.compile("(?i).*(?:\\.(?:jpe?g|webp|png|svg|bmp|gif|ico|avif|mp4|flv|webm|m3u8|mov|mp3|zip|exe|apk|jar)|/(?:download|file|preview|thumbnail|cover|logo)(?:/.*)?)$", Pattern.DOTALL);
    private static final List<String> NAV = List.of("jumpurl", "weburl", "shareurl", "qqdocurl", "网页链接", "跳转链接", "链接", "link", "url");
    private static final List<String> VIDEO = List.of("b23.tv", "bilibili.com", "bili2233.cn", "v.qq.com", "douyin.com", "kuaishou.com", "gifshow.com", "youku.com", "iqiyi.com", "youtube.com", "youtu.be", "mgtv.com", "ixigua.com", "acfun.cn", "weishi.qq.com", "xhslink.com", "xiaohongshu.com");

    public static <T> T during(GroupMessage original, GroupMessage normalized, Map<?,?> event, Supplier<T> callback) {
        Context previous = CURRENT.get();
        boolean trace=normalized!=original && dev.penguinsuit.config.BridgeLog.detailed("media");
        ShareLink link = parse(original.getContent(), event, trace);
        CURRENT.set(new Context(normalized, link));
        try { return callback.get(); }
        finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
    }
    static ShareLink capture(GroupMessage message) {
        Context c = CURRENT.get();
        return c != null && c.message == message ? c.link : null;
    }
    public static ShareLink parse(String content, Map<?,?> event) {
        return parse(content,event,false);
    }
    private static ShareLink parse(String content, Map<?,?> event, boolean trace) {
        if (content == null || content.isBlank()) return null;
        String text = content.stripLeading();
        if (!text.startsWith("[卡片消息]")) {
            if (text.length() > 4096 || !text.contains("://") || !text.equals(QqShareSummary.preview(text))) return null;
            var pages = new LinkedHashMap<String,URI>();
            var match = URL.matcher(text);
            while (match.find()) {
                String raw = trimEnd(match.group());
                URI uri = webpage(raw);
                if (uri != null && videoHost(uri)) pages.put(raw,uri);
            }
            return pages.isEmpty() ? null : new ShareLink(pages.firstEntry().getValue(),pages);
        }
        var card = new CardData();
        String body = text.substring("[卡片消息]".length(), Math.min(text.length(),32768)).replace("\\r\\n", "\n").replace("\\n", "\n");
        for (String line : body.lines().limit(64).toList()) {
            if (line.startsWith("[关联消息]") || line.startsWith("[消息内容]") || line.startsWith("=== ")) break;
            var m = FIELD.matcher(line);
            if (m.matches()) card.field(m.group(1),m.group(2));
        }
        // QQ can supply the actual page in the structured card even if Penguin's summary omitted it.
        card.readCard(event);
        // A reply can also contain the other person's card. Never borrow its page.
        if (event.get("msg_elements") instanceof List<?> elements && event.get("message_scene") instanceof Map<?,?> scene
                && scene.get("ext") instanceof List<?> ext) {
            String own=ext.stream().limit(64).filter(String.class::isInstance).map(String.class::cast)
                    .filter(v->v.startsWith("msg_idx=") && v.length()>8 && v.length()<=4104)
                    .map(v->v.substring(8)).findFirst().orElse(null);
            if (own!=null) for (var e:elements.stream().limit(32).toList()) {
                if (e instanceof Map<?,?> item && own.equals(item.get("msg_idx"))) {
                    card.matchedElement=true;
                    card.readCard(item);
                }
            }
        }
        URI page=card.resolve(text);
        if (trace) dev.penguinsuit.PenguinSuit.LOG.info("[share] card {}",card.describe(event,page));
        return page==null?null:new ShareLink(page,Map.of());
    }

    private static final List<String> CARD_OBJECTS=List.of("ark","ark_data","arkData","card","mini_program","miniapp","mini_app",
            "miniProgram","miniApp","mini_app_info","mini_program_info","embed","embeds");
    private static final List<String> WRAPPERS=List.of("json","data","content","ark_data","arkData","mini_program","miniapp","mini_app","miniProgram","miniApp","detail_1","detail","news");
    private static final Set<String> DISPLAY_FIELDS=Set.of("title","preview","sourcelogo","source");
    private static final List<String> VIDEO_FIELDS=List.of("bvid","aid","avid","pagepath","qqdocurl","path","jumpurl","url","scheme","weburl","shareurl");
    private static final com.google.gson.Gson JSON=new com.google.gson.Gson();

    /** Restricted to this card: quoted messages, attachments and preview URLs are not navigation sources. */
    private static final class CardData {
        private final Map<String,Set<String>> values=new LinkedHashMap<>();
        private final Set<String> containers=new LinkedHashSet<>();
        private int nodes, maxDepth, fieldCount;
        private boolean hasFields, displayOnly=true, extraUrlField;
        private boolean matchedElement, limited, malformed;
        private String target="none";

        void readCard(Map<?,?> event) {
            for (String key:List.of("jump_url","jumpUrl","share_url","shareUrl","web_url","webUrl","qqdocurl","qqDocUrl","bvid","aid","avid","page_path","pagePath","pagepath"))
                field(key,event.get(key));
            for (String key:CARD_OBJECTS) {
                Object data=event.get(key);
                if (data==null) continue;
                containers.add(key);
                if (data instanceof List<?> list && !list.isEmpty()) data=list.getFirst();
                readObject(data,1);
            }
        }
        private void readObject(Object data,int depth) {
            if (data==null) return;
            if (depth>6 || ++nodes>48) { limited=true; return; }
            if (data instanceof String json) {
                if (json.length()>16384) { limited=true; return; }
                if (!json.stripLeading().startsWith("{")) return;
                try { data=JSON.fromJson(json,Map.class); }
                catch (com.google.gson.JsonParseException ignored) { malformed=true; return; }
            }
            if (!(data instanceof Map<?,?> map)) return;
            maxDepth=Math.max(depth,maxDepth);
            int seen=0;
            for (var entry:map.entrySet()) {
                if (++seen>64) { limited=true; break; }
                if (entry.getKey() instanceof String key) field(key,entry.getValue());
            }
            // Penguin's ark_data.fields can contain navigation omitted from the flattened content.
            // Read this map only inside the selected card, never in a message reference or attachment.
            if (map.get("fields") instanceof Map<?,?> fields) {
                hasFields=true;
                fieldCount+=fields.size();
                int count=0;
                for (Object name:fields.keySet()) {
                    if (++count>64 || !(name instanceof String k) || k.length()>32) { displayOnly=false; break; }
                    String key=fieldKey(k);
                    if (!DISPLAY_FIELDS.contains(key)) displayOnly=false;
                    if (key.contains("url") && !NAV.contains(key)) extraUrlField=true;
                }
                readObject(fields,depth+1);
            }
            if (map.get("kv") instanceof List<?> rows) for (Object row:rows.stream().limit(64).toList()) {
                if (row instanceof Map<?,?> r && r.get("key") instanceof String k) {
                    field(k,r.get("value"));
                    if (WRAPPERS.contains(k)) readObject(r.get("value"),depth+1);
                }
            }
            if (map.get("meta") instanceof Map<?,?> meta) {
                for (String key:List.of("detail_1","detail","news")) readObject(meta.get(key),depth+1);
            } else if (map.get("meta") instanceof String json) readObject(json,depth+1);
            for (String key:WRAPPERS) readObject(map.get(key),depth+1);
        }
        private static String fieldKey(String name) {
            return name.toLowerCase(Locale.ROOT).replace("_","").replace("#","");
        }
        private void field(String name,Object value) {
            if (name.length()>32 || !(value instanceof String || value instanceof Number)) return;
            String key=fieldKey(name);
            if (!NAV.contains(key) && !VIDEO_FIELDS.contains(key) && !DISPLAY_FIELDS.contains(key)) return;
            String v=value instanceof Double d && d==Math.rint(d) && Math.abs(d)<9_007_199_254_740_992L
                    ? Long.toString(d.longValue()) : value.toString().strip();
            if (v.isBlank()) return;
            if (v.length()>2048) { limited=true; return; }
            Set<String> entries=values.computeIfAbsent(key,k->new LinkedHashSet<>());
            if (entries.size()<8) entries.add(v.replace("\\/","/").replace("&amp;","&"));
            else limited=true;
        }
        URI resolve(String text) {
            URI best=null;
            int score=0;
            for (String key:NAV) for (String value:values.getOrDefault(key,Set.of())) {
                URI uri=webpage(value);
                if (uri==null) continue;
                int rank=(videoHost(uri)?4:1) + ("https".equalsIgnoreCase(uri.getScheme())?1:0);
                if (rank>score) { score=rank; best=uri; target="direct:"+key; }
            }
            if (score>=4) return best;
            if (text.contains("哔哩哔哩") || text.toLowerCase(Locale.ROOT).contains("bilibili") || values.containsKey("bvid")
                    || values.getOrDefault("source",Set.of()).stream().anyMatch(s->s.equals("哔哩哔哩") || s.equalsIgnoreCase("bilibili"))) {
                for (String key:VIDEO_FIELDS) for (String value:values.getOrDefault(key,Set.of())) {
                    URI page=videoPage(key,value);
                    if (page!=null) { target="video:"+key; return page; }
                }
            }
            return best;
        }
        // No event values, arbitrary keys, identities or URLs in diagnostics.
        String describe(Map<?,?> event,URI page) {
            boolean candidate=values.keySet().stream().anyMatch(k->NAV.contains(k)||VIDEO_FIELDS.contains(k));
            String reason=page!=null?"ok":limited?"limit":malformed?"invalid-json":candidate?"unresolved-field":"no-navigation-field";
            return "target="+target+" reason="+reason+" fields="+values.keySet()+" containers="+containers+" depth="+maxDepth
                    +(hasFields?" fieldCount="+fieldCount+" displayOnly="+(fieldCount>0 && displayOnly)+" extraUrlField="+extraUrlField:"")
                    +" elements="+(matchedElement?"matched":event.containsKey("msg_elements")?"unmatched":"absent")
                    +" parallel="+event.containsKey("parallel_message");
        }
    }

    private static URI videoPage(String key,String value) {
        if (key.equals("aid") || key.equals("avid")) value="aid="+value;
        for (int level=0;level<=2;level++) {
            if (value.matches("bilibili://video/[1-9][0-9]{0,18}([?#].*)?"))
                value="aid="+value.substring("bilibili://video/".length()).split("[?#]",2)[0];
            if (key.equals("pagepath") || key.equals("path") || key.equals("qqdocurl") || key.equals("scheme")) {
                URI page=biliPage(value);
                if (page!=null) return page;
                // Only an explicit navigation parameter in a mini-program route may hold a nested short link.
                int query=value.indexOf('?');
                if (query>=0 && !value.startsWith("http://") && !value.startsWith("https://")) {
                    for (String pair:value.substring(query+1).split("&",33)) {
                        int eq=pair.indexOf('=');
                        if (eq<1 || !NAV.contains(pair.substring(0,eq).toLowerCase(Locale.ROOT).replace("_",""))) continue;
                        String raw=pair.substring(eq+1);
                        try { page=biliPage(raw.contains("%")?URLDecoder.decode(raw,StandardCharsets.UTF_8):raw); }
                        catch (IllegalArgumentException ignored) { continue; }
                        if (page!=null) return page;
                    }
                }
            }
            var bv=VIDEO_ID.matcher(value); var aid=AID.matcher(value);
            String id=bv.find()?bv.group(1):aid.find()?"av"+aid.group(1):null;
            if (id!=null) return URI.create("https://www.bilibili.com/video/"+id);
            if (level==2 || !value.contains("%")) break;
            try { value=URLDecoder.decode(value,StandardCharsets.UTF_8); }
            catch (IllegalArgumentException ignored) { break; }
        }
        return null;
    }
    private static URI biliPage(String value) {
        URI page=webpage(value);
        if (page==null) return null;
        String host=page.getHost().toLowerCase(Locale.ROOT);
        for (String h:List.of("b23.tv","bilibili.com","bili2233.cn"))
            if ((host.equals(h)||host.endsWith("."+h)) && page.getPath().length()>1) return page;
        return null;
    }
    private static boolean videoHost(URI uri) {
        String host=uri.getHost().toLowerCase(Locale.ROOT);
        return VIDEO.stream().anyMatch(h -> host.equals(h) || host.endsWith("."+h));
    }
    private static URI webpage(String value) {
        if (value==null || value.length()>2048) return null;
        try {
            URI uri=URI.create(value);
            String scheme=uri.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || uri.getHost()==null
                    || uri.getRawUserInfo()!=null || (uri.getPort()!=-1 && uri.getPort()!=443 && uri.getPort()!=80)) return null;
            String host=uri.getHost().toLowerCase(Locale.ROOT);
            if (!host.matches("[a-z0-9.-]+\\.[a-z]{2,63}") || host.endsWith(".local") || host.endsWith(".internal")
                    || host.endsWith(".localhost") || host.endsWith(".lan") || host.endsWith(".home")
                    || host.endsWith(".qpic.cn") || host.endsWith(".gtimg.cn") || host.endsWith(".ugcimg.cn")
                    || host.endsWith(".hdslb.com") || host.endsWith(".qqbot.cn") || host.startsWith("download.")) return null;
            if (RESOURCE.matcher(uri.getPath()).matches() || value.matches("(?i).*[?&](?:rkey|signature|fileid|access_token|authkey|x-oss-signature|x-amz-signature)=.*")) return null;
            return uri;
        } catch (IllegalArgumentException ignored) { return null; }
    }
    private static String trimEnd(String raw) {
        int end=raw.length();
        while (end>0 && ").,;!".indexOf(raw.charAt(end-1))>=0) end--;
        return raw.substring(0,end);
    }
    private static Style linkStyle(Style style, URI page) {
        return style.withColor(ChatFormatting.AQUA).withUnderlined(true).withClickEvent(new ClickEvent.OpenUrl(page))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal("打开网页："+page.getHost())));
    }
    private record Span(int from, int to, URI page) {}
    public MutableComponent decorate(Component audited) {
        String text=audited.getString();
        if (text.isBlank()) return audited.copy();
        if (inlinePages.isEmpty()) {
            int start=text.startsWith("[") && text.indexOf("] ")>0 ? text.indexOf("] ")+2 : 0;
            MutableComponent result=Component.empty();
            if (start>0) result.append(text.substring(0,start));
            return result.append(Component.literal(text.substring(start)).withStyle(style->linkStyle(style,page)));
        }
        // Mentions and moderation can change text offsets. Match whole surviving URLs only.
        var spans=new ArrayDeque<Span>();
        var match=URL.matcher(text);
        while (match.find()) {
            String raw=trimEnd(match.group());
            URI target=inlinePages.get(raw);
            if (target!=null) spans.add(new Span(match.start(),match.start()+raw.length(),target));
        }
        if (spans.isEmpty()) return audited.copy();
        MutableComponent result=Component.empty();
        int[] position={0};
        audited.visit((style,part)->{
            int left=position[0], right=left+part.length(); position[0]=right;
            int cursor=left;
            while (!spans.isEmpty() && spans.peek().from()<right) {
                Span span=spans.peek();
                int a=Math.max(span.from(),left), b=Math.min(span.to(),right);
                if (cursor<a) result.append(Component.literal(part.substring(cursor-left,a-left)).setStyle(style));
                if (a<b) result.append(Component.literal(part.substring(a-left,b-left)).setStyle(linkStyle(style,span.page())));
                cursor=b;
                if (span.to()>right) break;
                spans.remove();
            }
            if (cursor<right) result.append(Component.literal(part.substring(cursor-left)).setStyle(style));
            return Optional.empty();
        },Style.EMPTY);
        return result;
    }
}
