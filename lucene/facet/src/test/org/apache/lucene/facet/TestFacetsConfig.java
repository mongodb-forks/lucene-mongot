/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.lucene.facet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.apache.lucene.document.Document;
import org.apache.lucene.facet.sortedset.SortedSetDocValuesFacetField;
import org.apache.lucene.facet.taxonomy.IntAssociationFacetField;
import org.apache.lucene.facet.taxonomy.directory.DirectoryTaxonomyReader;
import org.apache.lucene.facet.taxonomy.directory.DirectoryTaxonomyWriter;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.DocValuesType;
import org.apache.lucene.index.IndexOptions;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexableField;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.tests.analysis.MockAnalyzer;
import org.apache.lucene.tests.util.TestUtil;
import org.apache.lucene.util.ArrayUtil;
import org.apache.lucene.util.IOUtils;

public class TestFacetsConfig extends FacetTestCase {

  public void testPathToStringAndBack() throws Exception {
    int iters = atLeast(1000);
    for (int i = 0; i < iters; i++) {
      int numParts = TestUtil.nextInt(random(), 1, 6);
      String[] parts = new String[numParts];
      for (int j = 0; j < numParts; j++) {
        String s;
        while (true) {
          s = TestUtil.randomUnicodeString(random());
          if (s.length() > 0) {
            break;
          }
        }
        parts[j] = s;
      }

      String s = FacetsConfig.pathToString(parts);
      String[] parts2 = FacetsConfig.stringToPath(s);
      assertTrue(Arrays.equals(parts, parts2));
    }
  }

  /**
   * Mirrors the private escape character in {@link FacetsConfig}, which is part of the on-disk
   * encoding.
   */
  private static final char ESCAPE_CHAR = '\u001E';

  private static final String D = String.valueOf(FacetsConfig.DELIM_CHAR);
  private static final String E = String.valueOf(ESCAPE_CHAR);

  public void testPathToStringEscaping() {
    // Each row: path components, then the expected encoded string.
    String[][] cases = {
      {"a", "a"},
      {"a", "b", "a" + D + "b"},
      {D, E + D},
      {E, E + E},
      {D + D, E + D + E + D},
      {E + E, E + E + E + E},
      {D + "abc" + D, E + D + "abc" + E + D},
      {"a" + E + E + "b", "a" + E + E + E + E + "b"},
      {"ab" + D, E + "cd", "ab" + E + D + D + E + E + "cd"},
      {D + E + D, E + E, E + D + E + E + E + D + D + E + E + E + E},
      {"é中😀", "é中😀"},
    };
    for (String[] c : cases) {
      String[] parts = ArrayUtil.copyOfSubArray(c, 0, c.length - 1);
      String expected = c[c.length - 1];
      assertEquals(Arrays.toString(parts), expected, FacetsConfig.pathToString(parts));
      assertArrayEquals(parts, FacetsConfig.stringToPath(expected));
    }
  }

  public void testPathToStringPrefix() {
    String[] parts = {"dim", D + "x", "y" + E, "z"};
    assertEquals("", FacetsConfig.pathToString(parts, 0));
    for (int length = 1; length <= parts.length; length++) {
      assertEquals(
          FacetsConfig.pathToString(ArrayUtil.copyOfSubArray(parts, 0, length)),
          FacetsConfig.pathToString(parts, length));
    }
    assertEquals(
        FacetsConfig.pathToString(parts), FacetsConfig.pathToString("dim", D + "x", "y" + E, "z"));
  }

  public void testPathToStringRejectsEmptyComponent() {
    expectThrows(
        IllegalArgumentException.class, () -> FacetsConfig.pathToString(new String[] {"a", ""}));
    expectThrows(IllegalArgumentException.class, () -> FacetsConfig.pathToString("", "a"));
  }

  public void testPathToStringRandomSpecialCharacters() {
    // Unlike testPathToStringAndBack, this alphabet is dense in the two characters that need
    // escaping, so escapes land at the start, end and in consecutive positions of components.
    char[] alphabet = {FacetsConfig.DELIM_CHAR, ESCAPE_CHAR, 'a', 'b', 'é', '中'};
    int iters = atLeast(1000);
    for (int i = 0; i < iters; i++) {
      String[] parts = new String[TestUtil.nextInt(random(), 1, 5)];
      for (int j = 0; j < parts.length; j++) {
        char[] chars = new char[TestUtil.nextInt(random(), 1, 8)];
        for (int k = 0; k < chars.length; k++) {
          chars[k] = alphabet[random().nextInt(alphabet.length)];
        }
        parts[j] = new String(chars);
      }
      String encoded = FacetsConfig.pathToString(parts);
      assertEquals(Arrays.toString(parts), escapeOneCharAtATime(parts), encoded);
      assertArrayEquals(parts, FacetsConfig.stringToPath(encoded));
    }
  }

  /** Reference encoder: the straightforward one-character-at-a-time form of pathToString. */
  private static String escapeOneCharAtATime(String[] parts) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) {
        sb.append(FacetsConfig.DELIM_CHAR);
      }
      for (char ch : parts[i].toCharArray()) {
        if (ch == FacetsConfig.DELIM_CHAR || ch == ESCAPE_CHAR) {
          sb.append(ESCAPE_CHAR);
        }
        sb.append(ch);
      }
    }
    return sb.toString();
  }

  /**
   * Path components carry the delimiter and escape characters so escaping is part of every check.
   */
  private static final String[] HIERARCHICAL_PATH = {"h" + D, "x" + E, "y"};

  private static final String FLAT_LABEL = "v" + D + E;

  public void testBuildIndexesSortedSetDrillDownTermsPerOption() throws Exception {
    for (FacetsConfig.DrillDownTermsIndexing option :
        FacetsConfig.DrillDownTermsIndexing.values()) {
      FacetsConfig config = new FacetsConfig();
      config.setHierarchical("hier", true);
      config.setDrillDownTermsIndexing("hier", option);
      config.setDrillDownTermsIndexing("flat", option);
      config.setIndexFieldName("flat", "$flat");

      Document doc = new Document();
      doc.add(new SortedSetDocValuesFacetField("hier", HIERARCHICAL_PATH));
      doc.add(new SortedSetDocValuesFacetField("flat", FLAT_LABEL));
      Document built = config.build(doc);

      String[] hier = dimAndPath("hier", HIERARCHICAL_PATH);
      String[] flat = dimAndPath("flat", FLAT_LABEL);
      assertEquals(
          option.toString(),
          expectedDrillDownTerms(option, hier),
          indexedTerms(built, FacetsConfig.DEFAULT_INDEX_FIELD_NAME));
      assertEquals(
          option.toString(), expectedDrillDownTerms(option, flat), indexedTerms(built, "$flat"));
      // Hierarchical dims get one doc values entry per prefix, flat dims only the full path:
      assertEquals(
          option.toString(),
          encodedPrefixes(hier, 1),
          sortedSetValues(built, FacetsConfig.DEFAULT_INDEX_FIELD_NAME));
      assertEquals(
          option.toString(),
          List.of(FacetsConfig.pathToString(flat)),
          sortedSetValues(built, "$flat"));
    }
  }

  public void testBuildIndexesTaxonomyDrillDownTermsPerOption() throws Exception {
    Directory taxoDir = newDirectory();
    DirectoryTaxonomyWriter taxoWriter = new DirectoryTaxonomyWriter(taxoDir);
    for (FacetsConfig.DrillDownTermsIndexing option :
        FacetsConfig.DrillDownTermsIndexing.values()) {
      FacetsConfig config = new FacetsConfig();
      config.setHierarchical("hier", true);
      config.setDrillDownTermsIndexing("hier", option);
      config.setDrillDownTermsIndexing("flat", option);
      config.setIndexFieldName("flat", "$flat");
      config.setDrillDownTermsIndexing("assoc", option);
      config.setIndexFieldName("assoc", "$assoc");

      Document doc = new Document();
      doc.add(new FacetField("hier", HIERARCHICAL_PATH));
      doc.add(new FacetField("flat", FLAT_LABEL));
      doc.add(new IntAssociationFacetField(5, "assoc", FLAT_LABEL));
      Document built = config.build(taxoWriter, doc);

      assertEquals(
          option.toString(),
          expectedDrillDownTerms(option, dimAndPath("hier", HIERARCHICAL_PATH)),
          indexedTerms(built, FacetsConfig.DEFAULT_INDEX_FIELD_NAME));
      assertEquals(
          option.toString(),
          expectedDrillDownTerms(option, dimAndPath("flat", FLAT_LABEL)),
          indexedTerms(built, "$flat"));
      assertEquals(
          option.toString(),
          expectedDrillDownTerms(option, dimAndPath("assoc", FLAT_LABEL)),
          indexedTerms(built, "$assoc"));
    }
    IOUtils.close(taxoWriter, taxoDir);
  }

  private static String[] dimAndPath(String dim, String... path) {
    String[] components = new String[1 + path.length];
    components[0] = dim;
    System.arraycopy(path, 0, components, 1, path.length);
    return components;
  }

  /** The drill-down terms {@code option} is documented to index, spelled out with pathToString. */
  private static List<String> expectedDrillDownTerms(
      FacetsConfig.DrillDownTermsIndexing option, String[] components) {
    int length = components.length;
    switch (option) {
      case NONE:
        return List.of();
      case FULL_PATH_ONLY:
        return encodedPrefixes(components, length);
      case DIMENSION_AND_FULL_PATH:
        List<String> terms = new ArrayList<>();
        terms.add(FacetsConfig.pathToString(components, 1));
        terms.add(FacetsConfig.pathToString(components, length));
        Collections.sort(terms);
        return terms;
      case ALL_PATHS_NO_DIM:
        return encodedPrefixes(components, 2);
      case ALL:
        return encodedPrefixes(components, 1);
      default:
        throw new AssertionError(option);
    }
  }

  /** pathToString of every prefix of at least {@code minLength} components, sorted. */
  private static List<String> encodedPrefixes(String[] components, int minLength) {
    List<String> prefixes = new ArrayList<>();
    for (int n = minLength; n <= components.length; n++) {
      prefixes.add(FacetsConfig.pathToString(components, n));
    }
    Collections.sort(prefixes);
    return prefixes;
  }

  /** Values of the indexed (drill-down) fields named {@code fieldName}, sorted. */
  private static List<String> indexedTerms(Document doc, String fieldName) {
    List<String> terms = new ArrayList<>();
    for (IndexableField field : doc.getFields(fieldName)) {
      if (field.fieldType().indexOptions() != IndexOptions.NONE) {
        terms.add(field.stringValue());
      }
    }
    Collections.sort(terms);
    return terms;
  }

  /** Values of the sorted set doc values fields named {@code fieldName}, sorted. */
  private static List<String> sortedSetValues(Document doc, String fieldName) {
    List<String> values = new ArrayList<>();
    for (IndexableField field : doc.getFields(fieldName)) {
      if (field.fieldType().docValuesType() == DocValuesType.SORTED_SET) {
        values.add(field.binaryValue().utf8ToString());
      }
    }
    Collections.sort(values);
    return values;
  }

  public void testAddSameDocTwice() throws Exception {
    // LUCENE-5367: this was a problem with the previous code, making sure it
    // works with the new code.
    Directory indexDir = newDirectory(), taxoDir = newDirectory();
    IndexWriter indexWriter =
        new IndexWriter(indexDir, newIndexWriterConfig(new MockAnalyzer(random())));
    DirectoryTaxonomyWriter taxoWriter = new DirectoryTaxonomyWriter(taxoDir);
    FacetsConfig facetsConfig = new FacetsConfig();
    Document doc = new Document();
    doc.add(new FacetField("a", "b"));
    doc = facetsConfig.build(taxoWriter, doc);
    // these two addDocument() used to fail
    indexWriter.addDocument(doc);
    indexWriter.addDocument(doc);
    indexWriter.close();
    IOUtils.close(taxoWriter);

    DirectoryReader indexReader = DirectoryReader.open(indexDir);
    DirectoryTaxonomyReader taxoReader = new DirectoryTaxonomyReader(taxoDir);
    IndexSearcher searcher = newSearcher(indexReader);
    FacetsCollector fc = searcher.search(MatchAllDocsQuery.INSTANCE, new FacetsCollectorManager());

    Facets facets = getTaxonomyFacetCounts(taxoReader, facetsConfig, fc);
    FacetResult res = facets.getTopChildren(10, "a");
    assertEquals(1, res.labelValues.length);
    assertEquals(2, res.labelValues[0].value);
    IOUtils.close(indexReader, taxoReader);

    IOUtils.close(indexDir, taxoDir);
  }

  public void testIsDimConfigured() {
    FacetsConfig config = new FacetsConfig();
    config.setIndexFieldName("configured1", "name");
    config.setMultiValued("configured2", true);
    config.setRequireDimCount("configured3", true);
    config.setHierarchical("configured4", true);
    config.setDrillDownTermsIndexing("configured5", FacetsConfig.DrillDownTermsIndexing.ALL);

    assertTrue(config.isDimConfigured("configured1"));
    assertTrue(config.isDimConfigured("configured2"));
    assertTrue(config.isDimConfigured("configured3"));
    assertTrue(config.isDimConfigured("configured4"));
    assertTrue(config.isDimConfigured("configured5"));

    assertFalse(config.isDimConfigured("unconfigured"));
  }

  /** LUCENE-5479 */
  public void testCustomDefault() {
    FacetsConfig config =
        new FacetsConfig() {
          @Override
          protected DimConfig getDefaultDimConfig() {
            DimConfig config = new DimConfig();
            config.hierarchical = true;
            return config;
          }
        };

    assertTrue(config.getDimConfig("foobar").hierarchical);
  }
}
