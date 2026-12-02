/*
 * Autopsy Forensic Browser
 *
 * Copyright 2022 Basis Technology Corp.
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

import com.twelvemonkeys.lang.StringUtil;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.validator.routines.DomainValidator;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.sleuthkit.autopsy.casemodule.Case;
import org.sleuthkit.autopsy.casemodule.NoCurrentCaseException;
import org.sleuthkit.autopsy.coreutils.Logger;
import org.sleuthkit.autopsy.ingest.IngestJobContext;
import org.sleuthkit.autopsy.keywordsearch.Chunker.Chunk;
import static org.sleuthkit.autopsy.keywordsearch.RegexQuery.CREDIT_CARD_NUM_PATTERN;
import org.sleuthkit.datamodel.Blackboard;
import org.sleuthkit.datamodel.BlackboardArtifact;
import org.sleuthkit.datamodel.BlackboardAttribute;
import org.sleuthkit.datamodel.Content;
import org.sleuthkit.datamodel.SleuthkitCase;
import org.sleuthkit.datamodel.TskCoreException;
import org.sleuthkit.datamodel.TskException;

/**
 * Searches text (file names and text chunks) for the keywords of the selected
 * keyword lists during ingest, collecting the first unique hit per keyword per
 * source, and creates the keyword hit artifacts for the hits.
 *
 * Performance notes:
 *
 * - Regular expressions are compiled once per JVM (cached by pattern string)
 * instead of twice per keyword per chunk.
 *
 * - Text is tokenized at most once per searched string and the tokens are
 * shared by all of the whole word keywords, using a single shared (thread
 * safe) Lucene analyzer, instead of creating an analyzer and re-tokenizing the
 * text for every whole word keyword.
 *
 * - Only the first hit for each (keyword, hit term) pair per source is kept,
 * since only the first hit is used to create an artifact.
 *
 * - Artifacts are created per source as soon as the source has been searched
 * (see makeArtifactsForSource), rather than for every source of the ingest job
 * in a single thread when the job finishes.
 */
final class InlineSearcher {

    private final List<KeywordList> keywordList;
    private static final int MIN_EMAIL_ADDR_LENGTH = 8;
    private static final Logger logger = Logger.getLogger(InlineSearcher.class.getName());

    /*
     * A thread safe analyzer (Lucene analyzers keep per thread token stream
     * components) shared by all searchers.
     */
    private static final Analyzer ANALYZER = new StandardAnalyzer();

    /*
     * Caches of compiled patterns (by pattern string; empty if the pattern is
     * invalid) and of keyword tokens (by search term).
     */
    private static final Map<String, Optional<Pattern>> PATTERN_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, List<String>> KEYWORD_TOKENS_CACHE = new ConcurrentHashMap<>();
    private static final int MAX_CACHE_SIZE = 10_000;

    private static final Pattern PHONE_NUMBER_LEADING_CHAR = Pattern.compile("^[^0-9\\(]");
    private static final Pattern IP_ADDRESS_LEADING_CHAR = Pattern.compile("^[^0-9]");
    private static final Pattern NON_NUMERIC_TRAILING_CHAR = Pattern.compile("[^0-9]$");
    private static final Pattern LEADING_BOUNDARY_CHARS = Pattern.compile("^" + KeywordSearchList.BOUNDARY_CHARACTERS + "*");
    private static final Pattern TRAILING_BOUNDARY_CHARS = Pattern.compile(KeywordSearchList.BOUNDARY_CHARACTERS + "*$");

    private final IngestJobContext context;

    static final Map<Long, List<UniqueKeywordHit>> uniqueHitMap = new ConcurrentHashMap<>();

    /*
     * The first unique hit for each hit keyword, by original keyword, by
     * source object ID, by ingest job ID.
     */
    static final Map<Long, Map<Long, Map<Keyword, Map<Keyword, UniqueKeywordHit>>>> uniqueHitMap2 = new ConcurrentHashMap<>();

    // Uses mostly native java and the lucene api to search the a given chuck
    // for Keywords. Create unique KeywordHits for any unique hit.
    InlineSearcher(List<String> keywordListNames, IngestJobContext context) {
        this.keywordList = new ArrayList<>();
        this.context = context;

        if (keywordListNames != null) {
            XmlKeywordSearchList loader = XmlKeywordSearchList.getCurrent();
            for (String name : keywordListNames) {
                keywordList.add(loader.getList(name));
            }
        }
    }

    /**
     * Gets a compiled, case insensitive pattern from the cache, compiling and
     * caching it if needed.
     *
     * @param regex The pattern string.
     *
     * @return The compiled pattern, or empty if the pattern is invalid.
     */
    private static Optional<Pattern> getCaseInsensitivePattern(String regex) {
        Optional<Pattern> pattern = PATTERN_CACHE.get(regex);
        if (pattern == null) {
            try {
                pattern = Optional.of(Pattern.compile(regex, Pattern.CASE_INSENSITIVE));
            } catch (IllegalArgumentException ex) {
                pattern = Optional.empty();
            }
            if (PATTERN_CACHE.size() > MAX_CACHE_SIZE) {
                PATTERN_CACHE.clear();
            }
            PATTERN_CACHE.put(regex, pattern);
        }
        return pattern;
    }

    /**
     * Gets the tokens of a whole word keyword search term from the cache,
     * tokenizing and caching them if needed.
     *
     * @param searchTerm The search term.
     *
     * @return The tokens.
     *
     * @throws IOException If there is an error tokenizing the term.
     */
    private static List<String> getKeywordTokens(String searchTerm) throws IOException {
        List<String> tokens = KEYWORD_TOKENS_CACHE.get(searchTerm);
        if (tokens == null) {
            List<String> newTokens = new ArrayList<>();
            try (TokenStream keywordstream = ANALYZER.tokenStream("field", searchTerm)) {
                CharTermAttribute attr = keywordstream.addAttribute(CharTermAttribute.class);
                keywordstream.reset();
                while (keywordstream.incrementToken()) {
                    newTokens.add(attr.toString());
                }
                keywordstream.end();
            }
            tokens = Collections.unmodifiableList(newTokens);
            if (KEYWORD_TOKENS_CACHE.size() > MAX_CACHE_SIZE) {
                KEYWORD_TOKENS_CACHE.clear();
            }
            KEYWORD_TOKENS_CACHE.put(searchTerm, tokens);
        }
        return tokens;
    }

    /**
     * The tokens of a searched text, with their offsets.
     */
    private static final class TokenizedText {

        private final String[] terms;
        private final int[] startOffsets;
        private final int[] endOffsets;
        private final int count;

        private TokenizedText(String[] terms, int[] startOffsets, int[] endOffsets, int count) {
            this.terms = terms;
            this.startOffsets = startOffsets;
            this.endOffsets = endOffsets;
            this.count = count;
        }

        static TokenizedText tokenize(String text) throws IOException {
            int capacity = Math.max(16, text.length() / 6);
            String[] terms = new String[capacity];
            int[] starts = new int[capacity];
            int[] ends = new int[capacity];
            int count = 0;
            try (TokenStream stream = ANALYZER.tokenStream("field", text)) {
                CharTermAttribute attr = stream.addAttribute(CharTermAttribute.class);
                OffsetAttribute offset = stream.addAttribute(OffsetAttribute.class);
                stream.reset();
                while (stream.incrementToken()) {
                    if (count == terms.length) {
                        int newCapacity = terms.length * 2;
                        terms = Arrays.copyOf(terms, newCapacity);
                        starts = Arrays.copyOf(starts, newCapacity);
                        ends = Arrays.copyOf(ends, newCapacity);
                    }
                    terms[count] = attr.toString();
                    starts[count] = offset.startOffset();
                    ends[count] = offset.endOffset();
                    count++;
                }
                stream.end();
            }
            return new TokenizedText(terms, starts, ends, count);
        }
    }

    /**
     * Search the chunk for the currently selected keywords.
     *
     * @param chunk
     * @param sourceID
     *
     * @throws TskCoreException
     */
    boolean searchChunk(Chunk chunk, long sourceID, int chunkId) throws TskCoreException {
        return searchString(chunk.getLowerCasedChunk(), sourceID, chunkId);
    }

    /**
     * Search a string for the currently selected keywords.
     *
     * @param text
     * @param sourceID
     *
     * @throws TskCoreException
     */
    boolean searchString(String text, long sourceID, int chunkId) throws TskCoreException {
        boolean hitFound = false;
        Map<Keyword, Map<Keyword, UniqueKeywordHit>> hitByKeyword = getMap(context.getJobId(), sourceID);
        TokenizedText[] tokenizedText = new TokenizedText[1]; // Tokenized lazily, at most once
        for (KeywordList list : keywordList) {
            List<Keyword> keywords = list.getKeywords();
            for (Keyword originalKeyword : keywords) {
                List<UniqueKeywordHit> keywordHits;
                if (originalKeyword.searchTermIsLiteral()) {
                    if (StringUtil.containsIgnoreCase(text, originalKeyword.getSearchTerm())) {
                        keywordHits = createKeywordHits(text, tokenizedText, originalKeyword, sourceID, chunkId, list.getName());
                    } else {
                        keywordHits = Collections.emptyList();
                    }
                } else {
                    Optional<Pattern> pattern = getCaseInsensitivePattern(originalKeyword.getSearchTerm());
                    if (pattern.isPresent()) {
                        keywordHits = createKeywordHits(text, pattern.get(), originalKeyword, sourceID, chunkId, list.getName());
                    } else {
                        keywordHits = Collections.emptyList(); // Invalid regex
                    }
                }

                if (!keywordHits.isEmpty()) {
                    hitFound = true;
                    Map<Keyword, UniqueKeywordHit> hitMap = hitByKeyword.computeIfAbsent(originalKeyword, k -> new ConcurrentHashMap<>());
                    for (UniqueKeywordHit hit : keywordHits) {
                        Keyword keywordCopy = new Keyword(hit.getHit(),
                                originalKeyword.searchTermIsLiteral(),
                                originalKeyword.searchTermIsWholeWord(),
                                list.getName(),
                                originalKeyword.getOriginalTerm());
                        // Only the first hit found is used for the artifact.
                        hitMap.putIfAbsent(keywordCopy, hit);
                    }
                }

                if (context.fileIngestIsCancelled()) {
                    return hitFound;
                }
            }
        }
        return hitFound;
    }

    /**
     * Creates the hits for a literal keyword, a substring or a whole word
     * search.
     */
    private List<UniqueKeywordHit> createKeywordHits(String text, TokenizedText[] tokenizedText, Keyword originalKeyword, long sourceID, int chunkId, String keywordListName) throws TskCoreException {
        if (originalKeyword.searchTermIsWholeWord()) {
            try {
                if (tokenizedText[0] == null) {
                    tokenizedText[0] = TokenizedText.tokenize(text);
                }
                return getExactMatchHits(text, tokenizedText[0], originalKeyword, sourceID, chunkId, keywordListName);
            } catch (IOException ex) {
                throw new TskCoreException("Failed to create exactMatch hits", ex);
            }
        }

        /**
         * For substring searches, the following pattern was arrived at through
         * trial and error in an attempt to reproduce the same hits we were
         * getting when we were using the TermComponent approach. This
         * basically looks for zero of more word characters followed optionally
         * by a dot or apostrophe, followed by the quoted lowercase substring
         * following by zero or more word characters followed optionally by a
         * dot or apostrophe. The reason that the dot and apostrophe characters
         * are being handled here is because the old code used to find hits in
         * domain names (e.g. hacks.ie) and possessives (e.g. hacker's). This
         * obviously works for English but is probably not sufficient for other
         * languages.
         */
        String searchPattern = "[\\w[\\.']]*" + java.util.regex.Pattern.quote(originalKeyword.getSearchTerm().toLowerCase()) + "[\\w[\\.']]*";
        Optional<Pattern> pattern = getCaseInsensitivePattern(searchPattern);
        if (!pattern.isPresent()) {
            return Collections.emptyList();
        }
        return createKeywordHits(text, pattern.get(), originalKeyword, sourceID, chunkId, keywordListName);
    }

    /**
     * This method very similar to RegexQuery createKeywordHits, with the
     * knowledge of solr removed.
     *
     * @param text
     * @param pattern         The compiled pattern for the keyword.
     * @param originalKeyword
     *
     * @return A list of KeywordHit objects.
     *
     * @throws TskCoreException
     */
    private List<UniqueKeywordHit> createKeywordHits(String text, Pattern pattern, Keyword originalKeyword, long sourceID, int chunkId, String keywordListName) throws TskCoreException {

        final HashMap<String, String> keywordsFoundInThisDocument = new HashMap<>();

        List<UniqueKeywordHit> hits = new ArrayList<>();

        boolean queryStringContainsWildcardSuffix = originalKeyword.getSearchTerm().endsWith(".*");

        try {
            String content = text;
            Matcher hitMatcher = pattern.matcher(content);
            // The default expressions are only run where a match can start.
            FastRegexSearch.Kind patternKind = FastRegexSearch.kindOf(pattern);
            int offset = 0;

            while (FastRegexSearch.find(hitMatcher, patternKind, content, offset)) {

                String hit = hitMatcher.group().toLowerCase();

                /**
                 * No need to continue on if the the string is "" nothing to
                 * find or do.
                 */
                if ("".equals(hit)) {
                    break;
                }

                offset = hitMatcher.end();
                final BlackboardAttribute.ATTRIBUTE_TYPE artifactAttributeType = originalKeyword.getArtifactAttributeType();

                // We attempt to reduce false positives for phone numbers and IP address hits
                // by querying Solr for hits delimited by a set of known boundary characters.
                // See KeywordSearchList.PHONE_NUMBER_REGEX for an example.
                // Because of this the hits may contain an extra character at the beginning or end that
                // needs to be chopped off, unless the user has supplied their own wildcard suffix
                // as part of the regex.
                if (!queryStringContainsWildcardSuffix
                        && (artifactAttributeType == BlackboardAttribute.ATTRIBUTE_TYPE.TSK_PHONE_NUMBER
                        || artifactAttributeType == BlackboardAttribute.ATTRIBUTE_TYPE.TSK_IP_ADDRESS)) {
                    if (artifactAttributeType == BlackboardAttribute.ATTRIBUTE_TYPE.TSK_PHONE_NUMBER) {
                        // For phone numbers replace all non numeric characters (except "(") at the start of the hit.
                        hit = PHONE_NUMBER_LEADING_CHAR.matcher(hit).replaceAll("");
                    } else {
                        // Replace all non numeric characters at the start of the hit.
                        hit = IP_ADDRESS_LEADING_CHAR.matcher(hit).replaceAll("");
                    }
                    // Replace all non numeric at the end of the hit.
                    hit = NON_NUMERIC_TRAILING_CHAR.matcher(hit).replaceAll("");

                    if (offset > 1) {
                        /*
                         * NOTE: our IP and phone number regex patterns look for
                         * boundary characters immediately before and after the
                         * keyword hit. After a match, Java pattern mather
                         * re-starts at the first character not matched by the
                         * previous match. This basically requires two boundary
                         * characters to be present between each pattern match.
                         * To mitigate this we are resetting the offest one
                         * character back.
                         */
                        offset--;
                    }
                }

                /**
                 * Boundary characters are removed from the start and end of the
                 * hit to normalize the hits. This is being done for substring
                 * searches only at this point. We don't do it for real regular
                 * expression searches because the user may have explicitly
                 * included boundary characters in their regular expression.
                 */
                if (originalKeyword.searchTermIsLiteral()) {
                    hit = LEADING_BOUNDARY_CHARS.matcher(hit).replaceAll("");
                    hit = TRAILING_BOUNDARY_CHARS.matcher(hit).replaceAll("");
                }

                /**
                 * The use of String interning is an optimization to ensure that
                 * we reuse the same keyword hit String object across all hits.
                 * Even though we benefit from G1GC String deduplication, the
                 * overhead associated with creating a new String object for
                 * every KeywordHit can be significant when the number of hits
                 * gets large.
                 */
                hit = hit.intern();

                // We will only create one KeywordHit instance per document for
                // a given hit.
                if (keywordsFoundInThisDocument.containsKey(hit)) {
                    continue;
                }
                keywordsFoundInThisDocument.put(hit, hit);

                if (artifactAttributeType == null) {
                    hits.add(new UniqueKeywordHit(chunkId, sourceID, KeywordSearchUtil.makeSnippet(content, hitMatcher, hit), hit, keywordListName, originalKeyword.searchTermIsWholeWord(), originalKeyword.searchTermIsLiteral(), originalKeyword.getArtifactAttributeType(), originalKeyword.getSearchTerm()));
                } else {
                    switch (artifactAttributeType) {
                        case TSK_EMAIL:
                            /*
                             * Reduce false positives by eliminating email
                             * address hits that are either too short or are not
                             * for valid top level domains.
                             */
                            if (hit.length() >= MIN_EMAIL_ADDR_LENGTH
                                    && DomainValidator.getInstance(true).isValidTld(hit.substring(hit.lastIndexOf('.')))) {
                                hits.add(new UniqueKeywordHit(chunkId, sourceID, KeywordSearchUtil.makeSnippet(content, hitMatcher, hit), hit, keywordListName, originalKeyword.searchTermIsWholeWord(), originalKeyword.searchTermIsLiteral(), originalKeyword.getArtifactAttributeType(), originalKeyword.getSearchTerm()));
                            }

                            break;
                        case TSK_CARD_NUMBER:
                            /*
                             * If searching for credit card account numbers, do
                             * extra validation on the term and discard it if it
                             * does not pass.
                             */
                            Matcher ccnMatcher = CREDIT_CARD_NUM_PATTERN.matcher(hit);

                            for (int rLength = hit.length(); rLength >= 12; rLength--) {
                                ccnMatcher.region(0, rLength);
                                if (ccnMatcher.find()) {
                                    final String group = ccnMatcher.group("ccn");
                                    if (CreditCardValidator.isValidCCN(group)) {
                                        hits.add(new UniqueKeywordHit(chunkId, sourceID, KeywordSearchUtil.makeSnippet(content, hitMatcher, hit), hit, keywordListName, originalKeyword.searchTermIsWholeWord(), originalKeyword.searchTermIsLiteral(), originalKeyword.getArtifactAttributeType(), originalKeyword.getSearchTerm()));
                                    }
                                }
                            }

                            break;
                        default:
                            hits.add(new UniqueKeywordHit(chunkId, sourceID, KeywordSearchUtil.makeSnippet(content, hitMatcher, hit), hit, keywordListName, originalKeyword.searchTermIsWholeWord(), originalKeyword.searchTermIsLiteral(), originalKeyword.getArtifactAttributeType(), originalKeyword.getSearchTerm()));
                            break;
                    }
                }
            }

        } catch (Throwable error) {
            /*
             * NOTE: Matcher.find() is known to throw StackOverflowError in rare
             * cases (see JIRA-2700). StackOverflowError is an error, not an
             * exception, and therefore needs to be caught as a Throwable. When
             * this occurs we should re-throw the error as TskCoreException so
             * that it is logged by the calling method and move on to the next
             * Solr document.
             */
            throw new TskCoreException("Failed to create keyword hits for chunk due to " + error.getMessage());
        }
        return hits;
    }

    /**
     * Clean up the memory that is being used for the given job.
     *
     * @param context
     */
    static void cleanup(IngestJobContext context) {
        uniqueHitMap2.remove(context.getJobId());
    }

    /**
     * Generates the artifacts for all of the remaining KeywordHits for an
     * ingest job.
     *
     * @param context
     */
    static void makeArtifacts(IngestJobContext context) throws TskException {
        Map<Long, Map<Keyword, Map<Keyword, UniqueKeywordHit>>> jobMap = uniqueHitMap2.get(context.getJobId());
        if (jobMap == null) {
            return;
        }
        for (Long sourceId : new ArrayList<>(jobMap.keySet())) {
            makeArtifactsForSource(context, sourceId);
            if (context.fileIngestIsCancelled()) {
                return;
            }
        }
    }

    /**
     * Generates the artifacts for the KeywordHits of a source that has been
     * completely searched and releases the memory used for the hits. This
     * should be called once the source will not be searched again in the
     * ingest job.
     *
     * @param context  The ingest job context.
     * @param sourceId The object ID of the source.
     *
     * @throws TskException If there is an error creating the artifacts.
     */
    static void makeArtifactsForSource(IngestJobContext context, long sourceId) throws TskException {
        Map<Long, Map<Keyword, Map<Keyword, UniqueKeywordHit>>> jobMap = uniqueHitMap2.get(context.getJobId());
        if (jobMap == null) {
            return;
        }
        Map<Keyword, Map<Keyword, UniqueKeywordHit>> mapByKeyword = jobMap.remove(sourceId);
        if (mapByKeyword == null || mapByKeyword.isEmpty()) {
            return;
        }

        SleuthkitCase tskCase = Case.getCurrentCase().getSleuthkitCase();
        Content content = null;
        for (Map.Entry<Keyword, Map<Keyword, UniqueKeywordHit>> item : mapByKeyword.entrySet()) {
            Keyword originalKeyword = item.getKey();
            Map<Keyword, UniqueKeywordHit> map = item.getValue();

            List<BlackboardArtifact> hitArtifacts = new ArrayList<>();
            for (Map.Entry<Keyword, UniqueKeywordHit> entry : map.entrySet()) {
                Keyword hitKeyword = entry.getKey();
                UniqueKeywordHit hit = entry.getValue();
                if (content == null) {
                    // All of the hits are for the same source; look it up once.
                    content = tskCase.getContentById(hit.getContentID());
                }
                BlackboardArtifact artifact;
                if (hit.isLiteral() && hit.isWholeWord()) {
                    artifact = LuceneQuery.createKeywordHitArtifact(content, originalKeyword, hitKeyword, hit, hit.getSnippet(), hitKeyword.getListName(), sourceId);
                } else {
                    artifact = RegexQuery.createKeywordHitArtifact(content, originalKeyword, hitKeyword, hit, hit.getSnippet(), hitKeyword.getListName(), sourceId);
                }
                // createKeywordHitArtifact has the potential to return null
                // when a CCN account is created.
                if (artifact != null) {
                    hitArtifacts.add(artifact);
                }
            }

            if (!hitArtifacts.isEmpty()) {
                try {
                    Blackboard blackboard = Case.getCurrentCaseThrows().getSleuthkitCase().getBlackboard();
                    blackboard.postArtifacts(hitArtifacts, "KeywordSearch", context.getJobId());
                } catch (NoCurrentCaseException | Blackboard.BlackboardException ex) {
                    logger.log(Level.SEVERE, "Failed to post KWH artifact to blackboard.", ex); //NON-NLS
                }
            }

            if (context.fileIngestIsCancelled()) {
                return;
            }
        }
    }

    /**
     * Searches tokenized text for exact (whole word) matches of a keyword and
     * creates the appropriate keyword hits.
     *
     * @param text            The searched text.
     * @param tokens          The tokens of the searched text.
     * @param originalKeyword The keyword.
     * @param sourceID        The source object ID.
     *
     * @return The hits.
     *
     * @throws IOException If there is an error tokenizing the keyword.
     */
    private List<UniqueKeywordHit> getExactMatchHits(String text, TokenizedText tokens, Keyword originalKeyword, long sourceID, int chunkId, String keywordListName) throws IOException {
        final HashMap<String, String> keywordsFoundInThisDocument = new HashMap<>();
        List<UniqueKeywordHit> hits = new ArrayList<>();

        List<String> keywordTokens = getKeywordTokens(originalKeyword.getSearchTerm());
        if (keywordTokens.isEmpty()) {
            return hits;
        }
        final String firstKeywordToken = keywordTokens.get(0);

        /*
         * This reproduces the matching of the original token stream based
         * implementation exactly: after a partial match fails, scanning resumes
         * after the token that failed to match, and a match that runs off the
         * end of the text is a match ending at the last matched token.
         */
        for (int i = 0; i < tokens.count; i++) {
            if (!tokens.terms[i].equals(firstKeywordToken)) {
                continue;
            }

            int startOffset = tokens.startOffsets[i];
            int endOffset = tokens.endOffsets[i];
            boolean match = true;

            for (int index = 1; index < keywordTokens.size(); index++) {
                if (i + 1 < tokens.count) {
                    i++;
                    if (!tokens.terms[i].equals(keywordTokens.get(index))) {
                        match = false;
                        break;
                    } else {
                        endOffset = tokens.endOffsets[i];
                    }
                }
            }

            if (match) {
                String hit = text.subSequence(startOffset, endOffset).toString();

                // We will only create one KeywordHit instance per document for
                // a given hit.
                if (keywordsFoundInThisDocument.containsKey(hit)) {
                    continue;
                }
                keywordsFoundInThisDocument.put(hit, hit);

                hits.add(new UniqueKeywordHit(chunkId, sourceID, KeywordSearchUtil.makeSnippet(text, startOffset, endOffset, hit), hit, keywordListName, originalKeyword.searchTermIsWholeWord(), originalKeyword.searchTermIsLiteral(), originalKeyword.getArtifactAttributeType(), originalKeyword.getOriginalTerm()));
            }
        }

        return hits;
    }

    /**
     * Get the keyword map for the given job and source.
     *
     * @param jobId
     * @param sourceID
     *
     * @return
     */
    static private Map<Keyword, Map<Keyword, UniqueKeywordHit>> getMap(long jobId, long sourceID) {
        return uniqueHitMap2
                .computeIfAbsent(jobId, id -> new ConcurrentHashMap<>())
                .computeIfAbsent(sourceID, id -> new ConcurrentHashMap<>());
    }

    // KeywordHit is not unique enough for finding duplicates, this class 
    // extends the KeywordHit class to make truely unique hits.
    static class UniqueKeywordHit extends KeywordHit {

        private final String listName;
        private final boolean isLiteral;
        private final boolean isWholeWord;
        private final BlackboardAttribute.ATTRIBUTE_TYPE artifactAtrributeType;
        private final String originalSearchTerm;

        UniqueKeywordHit(int chunkId, long sourceID, String snippet, String hit, String listName, boolean isWholeWord, boolean isLiteral, BlackboardAttribute.ATTRIBUTE_TYPE artifactAtrributeType, String originalSearchTerm) {
            super(chunkId, sourceID, snippet, hit);

            this.listName = listName;
            this.isWholeWord = isWholeWord;
            this.isLiteral = isLiteral;
            this.artifactAtrributeType = artifactAtrributeType;
            this.originalSearchTerm = originalSearchTerm;
        }

        @Override
        public int compareTo(KeywordHit other) {
            return compare((UniqueKeywordHit) other);
        }

        private int compare(UniqueKeywordHit other) {
            return Comparator.comparing(UniqueKeywordHit::getSolrObjectId)
                    .thenComparing(UniqueKeywordHit::getChunkId)
                    .thenComparing(UniqueKeywordHit::getHit)
                    .thenComparing(UniqueKeywordHit::getSnippet)
                    .thenComparing(UniqueKeywordHit::isWholeWord)
                    .thenComparing(UniqueKeywordHit::isLiteral)
                    .thenComparing(UniqueKeywordHit::getArtifactAtrributeType)
                    .thenComparing(UniqueKeywordHit::getOriginalSearchTerm)
                    .thenComparing(UniqueKeywordHit::getListName)
                    .compare(this, other);
        }

        @Override
        public boolean equals(Object obj) {

            if (null == obj) {
                return false;
            }
            if (getClass() != obj.getClass()) {
                return false;
            }
            final UniqueKeywordHit other = (UniqueKeywordHit) obj;

            return getSnippet().equalsIgnoreCase(other.getSnippet())
                    && getSolrObjectId().equals(other.getSolrObjectId())
                    && getChunkId().equals(other.getChunkId())
                    && getHit().equalsIgnoreCase(other.getHit())
                    && listName.equalsIgnoreCase(other.getListName())
                    && isLiteral == other.isLiteral()
                    && isWholeWord == other.isWholeWord()
                    && originalSearchTerm.equalsIgnoreCase(other.getOriginalSearchTerm())
                    && (artifactAtrributeType != null ? artifactAtrributeType.equals(other.getArtifactAtrributeType()) : true);
        }

        @Override
        public int hashCode() {
            int hash = 3;
            hash = 67 * hash + super.hashCode();
            hash = 67 * hash + Objects.hashCode(this.listName);
            hash = 67 * hash + (this.isLiteral ? 1 : 0);
            hash = 67 * hash + (this.isWholeWord ? 1 : 0);
            hash = 67 * hash + Objects.hashCode(this.artifactAtrributeType);
            hash = 67 * hash + Objects.hashCode(this.originalSearchTerm);
            return hash;
        }

        String getListName() {
            return listName;
        }

        Boolean isLiteral() {
            return isLiteral;
        }

        Boolean isWholeWord() {
            return isWholeWord;
        }

        BlackboardAttribute.ATTRIBUTE_TYPE getArtifactAtrributeType() {
            return artifactAtrributeType;
        }

        String getOriginalSearchTerm() {
            return originalSearchTerm;
        }

    }
}
