package dev.penguinsuit.bridge;

import com.huhobot.penguin.qq.GroupMessage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Convert QQ shares before audit, indexing and the host's attachment-based image fallback. */
public final class QqShareSummary {
    private static final String CARD = "[卡片消息]";
    private static final Pattern HISTORY = Pattern.compile("^\\[(?:[^\\]\\r\\n]{1,128}的)?聊天记录]|^\\[(?:合并转发(?:消息)?|转发消息)]");
    private static final Pattern ENTRY = Pattern.compile("(?m)^===\\h*消息\\h*([1-9][0-9]{0,5})\\h*===\\h*$");
    private static final Pattern FLASH = Pattern.compile("^\\[(?:QQ)?闪传]\\(mqqapi://markdown/node\\?", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNSAFE = Pattern.compile("(?i)://|www\\.|%[0-9a-f]{2}%[0-9a-f]{2}|[{}<>]|(?:^|\\s)(?:preview|source_logo|jump_url)\\s*[:：]");
    private static final Pattern ARCHIVE = Pattern.compile("(?i).*\\.(?:zip|7z|rar|tar|gz|jar|pdf|docx?|xlsx?|pptx?|apk|exe)$");

    private QqShareSummary() {}

    public static GroupMessage normalize(GroupMessage message) {
        String content = message.getContent();
        var attachments = message.getAttachments();
        String summary = share(content);
        if (summary != null) {
            // Cover art is part of the card, not a second photo. Never inspect or fetch its URL.
            if (summary.equals("[QQ闪传]") && attachments != null) {
                for (var a : attachments) {
                    if (a != null && isFile(a)) {
                        summary = labelled(summary, filename(a));
                        break;
                    }
                }
            }
            return copy(message, summary, List.of());
        }
        if (attachments == null || attachments.isEmpty()) return message;
        List<Map<?, ?>> remaining = new ArrayList<>();
        int count = 0;
        String name = "";
        for (var a : attachments) {
            if (a == null) continue;
            if (isFile(a)) {
                if (++count == 1) name = filename(a);
            } else remaining.add(a);
        }
        if (count == 0) return message;
        String label = labelled(count == 1 ? "[文件]" : "[文件×" + count + "]", name);
        String caption = content.strip();
        if (caption.equals("[文件]") || caption.equals("[图片]") || caption.equals(name) || caption.equals(label)) caption = "";
        return copy(message, labelled(caption, label), remaining);
    }

    private static GroupMessage copy(GroupMessage m, String text, List<Map<?, ?>> attachments) {
        return new GroupMessage(m.getId(), m.getGroupId(), text, m.getUserId(), m.getUsername(),
                m.getMemberRole(), m.getTimestamp(), attachments);
    }

    private static boolean isFile(Map<?, ?> a) {
        String type = a.get("content_type") instanceof String s ? s.strip().toLowerCase(Locale.ROOT) : "";
        if (type.equals("voice") || type.startsWith("audio/") || type.startsWith("video/")
                || type.equals("video") || (a.get("asr_refer_text") instanceof String asr && !asr.isBlank())) return false;
        if (type.startsWith("image/") || type.equals("image")) return ARCHIVE.matcher(filename(a)).matches();
        return type.equals("file") || type.startsWith("application/") || type.startsWith("text/")
                || a.containsKey("file_id") || !filename(a).isEmpty();
    }

    private static String filename(Map<?, ?> a) {
        for (String key : List.of("filename", "file_name", "fileName", "name")) {
            if (!(a.get(key) instanceof String raw) || raw.contains("://")) continue;
            String base = raw.substring(1 + Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\')));
            String name = clean(base, 64);
            if (!name.isEmpty()) return name;
        }
        return "";
    }

    public static String preview(String content) {
        String summary = share(content);
        return summary == null ? content : summary;
    }

    private static String share(String content) {
        String text = content.stripLeading();
        // A merged transcript may contain thousands of characters of rich UI, old mentions and
        // nested cards. Count only consecutive outer separators; never replay the enclosed text.
        var history = HISTORY.matcher(text);
        if (history.find()) {
            String rest = text.substring(history.end()).stripLeading();
            if (rest.isEmpty() || rest.startsWith("===") || rest.startsWith("\\n") || rest.startsWith("\\r\\n")
                    || rest.startsWith("[消息内容]") || rest.startsWith("[发送者]")) {
                String label = text.startsWith("[群聊的聊天记录]") ? "[群聊的聊天记录]" : "[聊天记录]";
                var entries = ENTRY.matcher(rest.replace("\\r\\n", "\n").replace("\\n", "\n"));
                int count = 0;
                while (entries.find()) {
                    if (Integer.parseInt(entries.group(1)) != count + 1) return label;
                    count++;
                }
                return count == 0 ? label : label + " 共 " + count + " 条";
            }
        }
        if (FLASH.matcher(text).find()) return "[QQ闪传]";
        if (!text.startsWith(CARD)) return null;
        // Both real line breaks and escaped newlines occur in QQ's flattened card format.
        String body = text.substring(CARD.length(), Math.min(32768, text.length()))
                .replace("\\r\\n", "\n").replace("\\n", "\n");
        if (body.length() < 80 && !body.isBlank() && !body.strip().matches("小程序|图文H5|分享|链接")
                && body.indexOf('\n') < 0 && body.indexOf('\r') < 0 && !body.contains(":") && !body.contains("：")) return null;
        Map<String, String> fields = new HashMap<>();
        body.lines().limit(64).forEach(line -> {
            int split = line.indexOf(':');
            int wide = line.indexOf('：');
            if (split < 0 || (wide >= 0 && wide < split)) split = wide;
            if (split < 1 || split > 24) return;
            String key = line.substring(0, split).strip().toLowerCase(Locale.ROOT);
            switch (key) {
                case "source", "tag", "来源", "app_name", "title", "标题", "摘要", "summary", "desc", "描述" -> {
                    String value = clean(line.substring(split + 1), 64);
                    if (!value.isBlank()) fields.putIfAbsent(key, value);
                }
            }
        });
        String source = first(fields, "source", "tag", "来源", "app_name");
        if (source.length() > 20 || source.contains("[") || source.contains("]")) source = "";
        String title = first(fields, "title", "标题", "摘要", "summary", "desc", "描述")
                .replaceFirst("^\\[(?:QQ小程序|小程序|分享|链接|卡片消息)]\\s*", "");
        String label = source.isBlank() ? "[分享]" : "[" + source + "]";
        if (title.startsWith(label)) title = title.substring(label.length()).stripLeading();
        return title.isBlank() ? "[分享]" : labelled(label, title);
    }

    private static String first(Map<String, String> fields, String... keys) {
        for (String key : keys) if (fields.containsKey(key)) return fields.get(key);
        return "";
    }

    private static String clean(String value, int limit) {
        if (value.length() > 1024 || UNSAFE.matcher(value).find()) return "";
        String text = value.replaceAll("§[0-9a-fk-orA-FK-OR]", "").replaceAll("[§\\p{Cc}\\p{Zl}\\p{Zp}\\p{Cf}]", " ").strip();
        if (dev.penguinsuit.mention.MentionMessage.hasExplicit(text)) return "";
        return text.codePointCount(0, text.length()) <= limit ? text : text.substring(0, text.offsetByCodePoints(0, limit - 1)) + "…";
    }

    private static String labelled(String label, String value) {
        return label.isBlank() ? value : value.isBlank() ? label : label + " " + value;
    }
}
