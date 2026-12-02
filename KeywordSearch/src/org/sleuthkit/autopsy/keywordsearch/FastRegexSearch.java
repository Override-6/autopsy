/*
 * Autopsy Forensic Browser
 *
 * Copyright 2026 Basis Technology Corp.
 * Contact: carrier <at> sleuthkit <dot> org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.sleuthkit.autopsy.keywordsearch;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the matches of the default keyword regular expressions (email address,
 * URL, credit card number) in a text, with the same results as
 * {@link Matcher#find(int)} but without trying the expression at every
 * position of the text.
 *
 * For these expressions, a match always contains something that is cheap to
 * find: an "@", "://" or "www.", or twelve digits. The regex engine tries the
 * expression at every position, and for a position inside a long word it reads
 * to the end of the word and goes back again, so the time grows with the
 * square of the length of the words. Here the same compiled expression is
 * only run on the positions where a match can start, found from that anchor.
 * It is the same expression, run by the same engine, so the matches are the
 * same; only positions where it cannot match are not tried. Any other
 * expression is run as before.
 */
final class FastRegexSearch {

    /**
     * What is known about an expression.
     */
    enum Kind {
        GENERIC, EMAIL, URL, CCN
    }

    private FastRegexSearch() {
    }

    /**
     * Gets the kind of a compiled expression: one of the default ones, from the
     * text of the expression, or a generic one.
     */
    static Kind kindOf(Pattern pattern) {
        // Only expressions compiled as the lists do it, case insensitive.
        if (pattern.flags() != Pattern.CASE_INSENSITIVE) {
            return Kind.GENERIC;
        }
        String regex = pattern.pattern();
        if (regex.equals(KeywordSearchList.EMAIL_ADDRESS_REGEX)) {
            return Kind.EMAIL;
        } else if (regex.equals(KeywordSearchList.URL_REGEX)) {
            return Kind.URL;
        } else if (regex.equals(KeywordSearchList.CCN_REGEX)) {
            return Kind.CCN;
        }
        return Kind.GENERIC;
    }

    /**
     * Does what matcher.find(offset) does for the text the matcher was made
     * for: finds the first match that starts at or after the offset. If true,
     * group() and end() of the matcher give the match.
     *
     * @param matcher A matcher of the expression on the text.
     * @param kind    The kind of the expression of the matcher.
     * @param text    The text.
     * @param offset  Where to start.
     *
     * @return True if a match was found.
     */
    static boolean find(Matcher matcher, Kind kind, String text, int offset) {
        switch (kind) {
            case EMAIL:
                return findEmail(matcher, text, offset);
            case URL:
                return findUrl(matcher, text, offset);
            case CCN:
                return findCcn(matcher, text, offset);
            default:
                return matcher.find(offset);
        }
    }

    /*
     * An email address is local part, "@", domain. The local part is made of
     * letters, digits and % + _ - . with an optional "{" before and "}" after;
     * the domain of letters, digits, "-" and ".". A match contains one "@",
     * starts in the run of local part characters before it and ends in the
     * run of domain characters after it.
     */
    private static boolean isLocalChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '%' || c == '+' || c == '_' || c == '-' || c == '.' || c == '{' || c == '}';
    }

    private static boolean isDomainChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.';
    }

    private static boolean findEmail(Matcher matcher, String text, int offset) {
        int length = text.length();
        int at = offset;
        while ((at = text.indexOf('@', at)) >= 0) {
            int start = at;
            while (start > offset && isLocalChar(text.charAt(start - 1))) {
                start--;
            }
            int end = at + 1;
            while (end < length && isDomainChar(text.charAt(end))) {
                end++;
            }
            matcher.region(start, end);
            if (matcher.find()) {
                return true;
            }
            at++;
        }
        return false;
    }

    /*
     * A URL starts with http, https, ftp or ftps followed by "://", or with
     * "www.". So a match starts at most five characters before a "://" and at
     * a "www.". The end of the text is kept as the end of the region, because
     * the expression has a "$" in it.
     */
    private static boolean findUrl(Matcher matcher, String text, int offset) {
        int length = text.length();
        int nextScheme = -2; // position of the next "://" at or after the search position, -1 if none
        int nextWww = -2;
        int searchFrom = offset;
        int firstStart = offset; // starts below this have been tried
        while (searchFrom < length) {
            if (nextScheme != -1 && nextScheme < searchFrom) {
                nextScheme = text.indexOf("://", searchFrom); //NON-NLS
            }
            if (nextWww != -1 && nextWww < searchFrom) {
                nextWww = indexOfWww(text, searchFrom);
            }
            int anchor;
            if (nextScheme < 0 && nextWww < 0) {
                return false;
            } else if (nextScheme < 0) {
                anchor = nextWww;
            } else if (nextWww < 0) {
                anchor = nextScheme;
            } else {
                anchor = Math.min(nextScheme, nextWww);
            }
            for (int start = Math.max(firstStart, anchor - 5); start <= anchor; start++) {
                matcher.region(start, length);
                if (matcher.lookingAt()) {
                    return true;
                }
            }
            firstStart = anchor + 1;
            searchFrom = anchor + 1;
        }
        return false;
    }

    private static int indexOfWww(String text, int from) {
        int last = text.length() - 4;
        for (int i = from; i <= last; i++) {
            char c = text.charAt(i);
            if ((c == 'w' || c == 'W' || c > 127) && text.regionMatches(true, i, "www.", 0, 4)) { //NON-NLS
                return i;
            }
        }
        return -1;
    }

    /*
     * A credit card number is 12 to 19 digits with spaces or dashes between,
     * with an optional % and B before and ^ after. A match is in a run of
     * digits, spaces and dashes that has at least 12 digits, possibly with the
     * three other characters around it.
     */
    private static boolean findCcn(Matcher matcher, String text, int offset) {
        int length = text.length();
        int position = offset;
        while (position < length) {
            int runStart = -1;
            int digits = 0;
            int runEnd = -1;
            int i = position;
            for (; i < length; i++) {
                char c = text.charAt(i);
                boolean digit = c >= '0' && c <= '9';
                if (digit || c == ' ' || c == '-') {
                    if (runStart < 0) {
                        runStart = i;
                    }
                    if (digit) {
                        digits++;
                    }
                } else {
                    if (digits >= 12) {
                        runEnd = i;
                        break;
                    }
                    runStart = -1;
                    digits = 0;
                }
            }
            if (runEnd < 0) {
                if (digits < 12) {
                    return false;
                }
                runEnd = length;
            }
            matcher.region(Math.max(position, runStart - 2), Math.min(length, runEnd + 1));
            if (matcher.find()) {
                return true;
            }
            position = runEnd;
        }
        return false;
    }
}
