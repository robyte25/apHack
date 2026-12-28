package com.robert.aphack;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class Constants {
    public static final int MAX_TRASH_BATCH = 50;
    public static final int MAX_PURGE_BATCH = 50;
    public static final int MAX_DOWNLOAD_BATCH = 1200;
    public static final int MAX_NODES = 9999;
    public static final int MAX_LIMIT = 200;
    public static final String AP_DATE_FMT = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'";

    public static final List<String> USER_AGENTS = Arrays.asList(
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.1.2 Safari/605.1.1",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.3",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.3",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:120.0) Gecko/20100101 Firefox/120."
    );

    public static final Set<String> NORTH_AMERICA_TLDS = new HashSet<>(Arrays.asList("ca", "com"));

    public static final Set<String> EUROPEAN_TLDS = new HashSet<>(Arrays.asList(
            "at", "be", "bg", "hr", "ch", "cy", "cz", "dk", "ee", "fi", "fr", "de",
            "gr", "hu", "is", "ie", "it", "li", "lv", "lt", "lu", "mt", "no", "nl",
            "pl", "pt", "ro", "sk", "si", "es", "se", "uk"
    ));

    public static final Set<String> AGGREGATION_CATEGORIES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "allPeople", "clusterId", "familyMembers", "favorite", "location",
            "people", "things", "time", "type"
    )));

    private Constants() {}
}
