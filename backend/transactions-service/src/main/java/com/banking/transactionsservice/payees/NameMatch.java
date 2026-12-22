package com.banking.transactionsservice.payees;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * How well a typed name fits the name on an account. {@code accountName} is given only for a close match, so that a
 * wrong guess reveals nobody's name.
 */
public record NameMatch(Result result, String accountName) {
    public enum Result { MATCH, CLOSE_MATCH, NO_MATCH, UNAVAILABLE }

    static final NameMatch UNAVAILABLE = new NameMatch(Result.UNAVAILABLE, null);
    private static final Set<String> TITLES = Set.of("mr", "mrs", "ms", "miss", "mx", "dr", "prof");

    static NameMatch compare(String typed, String actual) {
        List<String> a = words(typed);
        List<String> b = words(actual);
        if (a.isEmpty() || b.isEmpty()) {
            return UNAVAILABLE;
        }
        if (a.stream().sorted().toList().equals(b.stream().sorted().toList())) {
            return new NameMatch(Result.MATCH, null);
        }
        return close(a, b) ? new NameMatch(Result.CLOSE_MATCH, actual) : new NameMatch(Result.NO_MATCH, null);
    }

    /** The same surname with a missing middle name, an initial or a short form (Sam, Samuel), or a slip of a letter or two. */
    private static boolean close(List<String> a, List<String> b) {
        String firstA = a.getFirst();
        String firstB = b.getFirst();
        boolean firstFits = firstA.startsWith(firstB) || firstB.startsWith(firstA);
        if (a.size() > 1 && b.size() > 1 && a.getLast().equals(b.getLast()) && firstFits) {
            return true;
        }
        String joinedA = String.join("", a);
        String joinedB = String.join("", b);
        int shortest = Math.min(joinedA.length(), joinedB.length());
        return shortest >= 5 && distance(joinedA, joinedB) <= (shortest >= 10 ? 2 : 1);
    }

    private static List<String> words(String name) {
        String plain = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT).replaceAll("['’]", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        var words = new ArrayList<>(List.of(plain.split(" ")));
        words.removeIf(word -> word.isEmpty() || TITLES.contains(word));
        return words;
    }

    /** Levenshtein distance. */
    private static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) previous[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int swap = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(swap, Math.min(previous[j], current[j - 1]) + 1);
            }
            previous = current;
        }
        return previous[b.length()];
    }
}
