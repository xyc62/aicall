package com.aicall.module.admin.service;

import com.aicall.common.BizException;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

/**
 * System keyword library: the shared 肯定 / 否定 / 拒绝 words that every inheriting script branch answers to.
 * The words are stored as they are written and matched literally by the runtime, so an edit reaches the calls
 * through the ordinary infra sync and no script has to be republished.
 */
@Service
public class DialogueKeywordService {
    public static final String SECTION = "dialogue";
    public static final List<String> CATEGORIES = List.of("accept", "deny", "refuse");
    /** A single character is allowed: the runtime matches it against a whole clause, never inside a longer word. */
    public static final int MIN_WORD_LENGTH = 1;
    public static final int MAX_WORD_LENGTH = 120;
    public static final int MAX_WORDS_PER_CATEGORY = 300;

    private static final Map<String, String> LABELS = Map.of("accept", "肯定", "deny", "否定", "refuse", "拒绝");
    /** The order the runtime asks the lists in: the first one to hold a word of the sentence wins. */
    private static final List<String> PRIORITY = List.of("refuse", "deny", "accept");
    /** What a fresh installation starts with, and what the admin page offers to fall back to. No word may stand
     *  inside a sentence that means the opposite ("挂了" in "等等别挂了"): the runtime only skips a word right
     *  behind "不", or behind a "别" it can tell is addressed to the listener ("您别挂了"), which is too narrow to
     *  make such a word safe for every script on the platform. */
    public static final Map<String, List<String>> INITIAL_WORDS = Map.of(
            "accept", List.of("是的", "对的", "没错", "好的", "好呀", "行的", "可以", "方便", "有兴趣", "想了解", "没问题", "说吧", "你继续"),
            "deny", List.of("不是", "没有", "不对", "不可以", "不行", "不方便", "搞错了", "打错", "还没", "不清楚", "不知道", "不认识"),
            "refuse", List.of(
                    "不需要", "不用", "不要了", "没必要", "别打了", "别再打了", "不要再打", "别再联系",
                    "不感兴趣", "没兴趣", "没有兴趣", "不考虑", "不想", "没时间", "没有时间", "没需求", "没有需求",
                    "算了", "再说吧", "不接", "没打算"
            )
    );
    private static final Pattern WORD_SEPARATOR = Pattern.compile("[,，、\\n]");
    private static final Pattern TRIM_QUOTES = Pattern.compile("^[\\s\"'“”‘’]+|[\\s\"'“”‘’]+$");

    private final SystemConfigService configService;

    public DialogueKeywordService(SystemConfigService configService) {
        this.configService = configService;
    }

    public void seedIfAbsent() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("enabled", true);
        defaults.putAll(INITIAL_WORDS);
        configService.seedIfAbsent(SECTION, defaults);
    }

    /** The effective library; a category that was never saved shows the initial words. */
    public Map<String, Object> current() {
        Map<String, Object> stored = configService.getDecryptedSection(SECTION);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", !Boolean.FALSE.equals(stored.get("enabled")));
        for (String category : CATEGORIES) {
            out.put(category, stored.containsKey(category) ? readWords(stored.get(category)) : INITIAL_WORDS.get(category));
        }
        return out;
    }

    /** Validates and saves the lists; whichever rule is broken, the message names the word that broke it. */
    public Map<String, Object> update(Map<String, Object> incoming, String operator) {
        Map<String, Object> stored = configService.getDecryptedSection(SECTION);
        Map<String, Object> payload = new LinkedHashMap<>();
        if (incoming == null || !incoming.containsKey("enabled")) {
            payload.put("enabled", !Boolean.FALSE.equals(stored.get("enabled")));
        } else if (incoming.get("enabled") instanceof Boolean enabled) {
            payload.put("enabled", enabled);
        } else {
            throw new BizException(422, "全平台生效开关必须为布尔值");
        }
        for (String category : CATEGORIES) {
            if (incoming == null || !incoming.containsKey(category)) {
                payload.put(category, stored.containsKey(category)
                        ? readWords(stored.get(category)) : INITIAL_WORDS.get(category));
            } else {
                payload.put(category, normalize(category, incoming.get(category)));
            }
        }
        configService.updateSection(SECTION, payload, operator);
        return current();
    }

    /**
     * Where the three lists trip over each other. Nothing here blocks a save, because the runtime has a fixed
     * order (拒绝, then 否定, then 肯定) for a sentence that hits several lists; the notes only make that visible.
     */
    public static List<Map<String, Object>> review(Map<String, Object> library) {
        List<Map<String, Object>> notes = new ArrayList<>();
        for (int i = 0; i < CATEGORIES.size(); i++) {
            for (int j = i + 1; j < CATEGORIES.size(); j++) {
                String first = CATEGORIES.get(i);
                String second = CATEGORIES.get(j);
                for (String a : readWords(library.get(first))) {
                    for (String b : readWords(library.get(second))) {
                        if (a.equals(b)) {
                            notes.add(note("duplicate", first, a, second, b));
                        } else if (b.length() > 1 && a.contains(b)) {
                            // A single character only answers to a clause of its own, so it never competes inside
                            // a longer word
                            notes.add(note("contained", second, b, first, a));
                        } else if (a.length() > 1 && b.contains(a)) {
                            notes.add(note("contained", first, a, second, b));
                        }
                    }
                }
            }
        }
        return notes;
    }

    private static Map<String, Object> note(String type, String category, String word, String other, String otherWord) {
        // The runtime asks 拒绝 first, then 否定, then 肯定, whichever list holds the longer word
        String winner = PRIORITY.indexOf(category) <= PRIORITY.indexOf(other) ? category : other;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("category", category);
        m.put("categoryLabel", LABELS.get(category));
        m.put("word", word);
        m.put("other", other);
        m.put("otherLabel", LABELS.get(other));
        m.put("otherWord", otherWord);
        m.put("winner", winner);
        m.put("winnerLabel", LABELS.get(winner));
        m.put("message", "duplicate".equals(type)
                ? "「" + word + "」同时属于" + LABELS.get(category) + "与" + LABELS.get(other) + "，按" + LABELS.get(winner) + "命中"
                : LABELS.get(category) + "词「" + word + "」包含在" + LABELS.get(other) + "词「" + otherWord
                        + "」里，两句都出现时按" + LABELS.get(winner) + "命中");
        return m;
    }

    private static List<String> normalize(String category, Object raw) {
        List<String> parts = new ArrayList<>();
        if (raw instanceof Collection<?> items) {
            for (Object item : items) {
                if (item != null) parts.add(String.valueOf(item));
            }
        } else if (raw instanceof String text) {
            parts.add(text);
        } else {
            throw new BizException(422, LABELS.get(category) + "词表必须是字符串数组");
        }
        List<String> words = new ArrayList<>();
        for (String part : parts) {
            for (String piece : WORD_SEPARATOR.split(part)) {
                String word = TRIM_QUOTES.matcher(piece).replaceAll("");
                if (word.isEmpty()) continue;
                if (word.length() < MIN_WORD_LENGTH || word.length() > MAX_WORD_LENGTH) {
                    throw new BizException(422, "「" + abbreviate(word) + "」长度需在 " + MIN_WORD_LENGTH + "–"
                            + MAX_WORD_LENGTH + " 个字符之间");
                }
                if (words.contains(word)) continue;
                if (words.size() >= MAX_WORDS_PER_CATEGORY) {
                    throw new BizException(422, LABELS.get(category) + "词表最多 " + MAX_WORDS_PER_CATEGORY + " 个词");
                }
                words.add(word);
            }
        }
        return words;
    }

    private static List<String> readWords(Object raw) {
        if (!(raw instanceof Collection<?> items)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object item : items) {
            String word = item == null ? "" : String.valueOf(item).trim();
            if (!word.isEmpty() && !out.contains(word)) out.add(word);
        }
        return out;
    }

    private static String abbreviate(String word) {
        return word.length() <= 20 ? word : word.substring(0, 20) + "…";
    }
}
