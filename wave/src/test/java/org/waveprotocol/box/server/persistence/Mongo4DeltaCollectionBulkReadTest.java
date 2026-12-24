/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.waveprotocol.box.server.persistence;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;

import junit.framework.TestCase;

import org.bson.BsonDocument;
import org.bson.BsonDocumentReader;
import org.bson.BsonDocumentWriter;
import org.bson.Document;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.DocumentCodec;
import org.bson.codecs.EncoderContext;
import org.bson.conversions.Bson;
import org.waveprotocol.box.server.persistence.mongodb4.Mongo4DeltaCollection;
import org.waveprotocol.box.server.persistence.mongodb4.Mongo4DeltaStoreUtil;
import org.waveprotocol.box.server.util.testing.TestingConstants;
import org.waveprotocol.box.server.waveserver.AppliedDeltaUtil;
import org.waveprotocol.box.server.waveserver.WaveServerTestUtil;
import org.waveprotocol.box.server.waveserver.WaveletDeltaRecord;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.testing.DeltaTestUtil;
import org.waveprotocol.wave.model.version.HashedVersion;

import java.util.Arrays;
import java.util.Iterator;

/** Covers the single-query read of a wavelet's history without needing a MongoDB. */
public final class Mongo4DeltaCollectionBulkReadTest extends TestCase {

  private static final WaveletName NAME = WaveletName.of(
      WaveId.of("example.com", "bulk-read-wave"), WaveletId.of("example.com", "conv+root"));
  private static final DeltaTestUtil UTIL = new DeltaTestUtil(TestingConstants.PARTICIPANT);

  private MongoCollection<Document> collection;

  public void testReadsWholeRangeWithOneQuery() throws Exception {
    WaveletDeltaRecord first = record(0);
    WaveletDeltaRecord second = record(1);
    WaveletDeltaRecord third = record(2);

    assertEquals(Arrays.asList(first, second, third),
        collectionReturning(first, second, third).getDeltas(0, 3));
    verify(collection, times(1)).find(any(Bson.class));
  }

  public void testStopsAtGap() throws Exception {
    WaveletDeltaRecord first = record(0);

    assertEquals(Arrays.asList(first),
        collectionReturning(first, record(2)).getDeltas(0, 3));
  }

  public void testSkipsDuplicateRecord() throws Exception {
    WaveletDeltaRecord first = record(0);
    WaveletDeltaRecord second = record(1);

    assertEquals(Arrays.asList(first, second),
        collectionReturning(first, first, second).getDeltas(0, 2));
  }

  @SuppressWarnings("unchecked")
  private Mongo4DeltaCollection collectionReturning(WaveletDeltaRecord... records) {
    Iterator<Document> documents =
        Arrays.stream(records).map(Mongo4DeltaCollectionBulkReadTest::storedForm).iterator();
    MongoCursor<Document> cursor = mock(MongoCursor.class);
    when(cursor.hasNext()).thenAnswer(invocation -> documents.hasNext());
    when(cursor.next()).thenAnswer(invocation -> documents.next());
    FindIterable<Document> query = mock(FindIterable.class);
    when(query.sort(any(Bson.class))).thenReturn(query);
    when(query.iterator()).thenReturn(cursor);
    collection = mock(MongoCollection.class);
    when(collection.find(any(Bson.class))).thenReturn(query);
    return new Mongo4DeltaCollection(NAME, collection, null);
  }

  /** Encodes and decodes the document, because values come back from MongoDB as other types. */
  private static Document storedForm(WaveletDeltaRecord record) {
    Document document = Mongo4DeltaStoreUtil.serialize(
        record, NAME.waveId.serialise(), NAME.waveletId.serialise());
    BsonDocument stored = new BsonDocument();
    DocumentCodec codec = new DocumentCodec();
    codec.encode(new BsonDocumentWriter(stored), document, EncoderContext.builder().build());
    return codec.decode(new BsonDocumentReader(stored), DecoderContext.builder().build());
  }

  private static WaveletDeltaRecord record(long version) throws Exception {
    HashedVersion appliedAt = HashedVersion.of(version, new byte[] {(byte) version});
    var delta = UTIL.makeNoOpDelta(appliedAt, 1234567890L, 1);
    var applied = WaveServerTestUtil.buildAppliedDelta(delta, 1234567890L);
    return new WaveletDeltaRecord(
        appliedAt, applied, AppliedDeltaUtil.buildTransformedDelta(applied, delta));
  }
}
