package io.github.monadrome.parallelinscope;

import java.util.ArrayList;
import java.util.List;

final class IdentifierLabels {
    private IdentifierLabels() {}

    static List<String> valid() {
        List<String> names = new ArrayList<>();
        for (String stem : List.of("Aa", "BB", "aa", "task", "Task")) {
            for (String suffix : List.of("", "Aa", "BB")) {
                for (String left : List.of("", " ")) {
                    for (String right : List.of("", " ")) {
                        names.add(left + stem + suffix + right);
                    }
                }
            }
        }
        return names;
    }

    static List<String> blanks() {
        return List.of("", " ", "\t\n");
    }
}
