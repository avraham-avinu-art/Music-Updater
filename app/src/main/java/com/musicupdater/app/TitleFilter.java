package com.musicupdater.app;

import org.json.JSONArray;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** User words/phrases affect update discovery only; explicit Search remains a separate choice. */
public final class TitleFilter {
    public static final int MAX_WORDS = 100, MAX_WORD_CHARS = 64;
    private static final Pattern MARKS = Pattern.compile("\\p{M}+"), SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+"), SPACES = Pattern.compile(" +");
    private static volatile Compiled cached;
    private static final class Compiled {
        final List<String> words, tokens = new ArrayList<>();
        Compiled(List<String> source) {
            words = new ArrayList<>(source);
            for (String word : words) tokens.add(" " + normalize(word) + " ");
        }
    }
    private TitleFilter() { }
    public static List<String> parse(JSONArray array) {
        if (array == null || array.length() > MAX_WORDS)
            throw new UserMessage.Input(AppText.title_filter_illegal_argument_exception);
        List<String> words = new ArrayList<>(); Set<String> normalized = new HashSet<>();
        for (int i = 0; i < array.length(); i++) {
            Object value = array.opt(i);
            if (!(value instanceof String)) throw new UserMessage.Input(AppText.title_filter_illegal_argument_exception_2);
            String word = ((String)value).trim();
            if (word.isEmpty() || word.length() > MAX_WORD_CHARS || word.matches("(?s).*[\\p{Cc}\\p{Cf}].*"))
                throw new UserMessage.Input(AppText.title_filter_illegal_argument_exception_3);
            String key = normalize(word);
            if (key.isEmpty()) throw new UserMessage.Input(AppText.title_filter_illegal_argument_exception_4);
            if (!normalized.add(key)) throw new UserMessage.Input(AppText.title_filter_illegal_argument_exception_5);
            words.add(word);
        }
        return Collections.unmodifiableList(words);
    }
    public static String normalize(String value) {
        String text = MARKS.matcher(Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKD)).replaceAll("").toLowerCase(Locale.ROOT);
        return SPACES.matcher(SEPARATORS.matcher(text).replaceAll(" ").trim()).replaceAll(" ");
    }
    public static boolean matches(String title, List<String> words) { return !matchedWord(title, words).isEmpty(); }
    public static String matchedWord(String title, List<String> words) {
        if (words == null || words.isEmpty()) return "";
        Compiled terms = cached;
        if (terms == null || !terms.words.equals(words)) { terms = new Compiled(words); cached = terms; }
        String normalized = " " + normalize(title) + " ";
        for (int i = 0; i < terms.tokens.size(); i++)
            if (terms.tokens.get(i).length() > 2 && normalized.contains(terms.tokens.get(i))) return terms.words.get(i);
        return "";
    }
}
