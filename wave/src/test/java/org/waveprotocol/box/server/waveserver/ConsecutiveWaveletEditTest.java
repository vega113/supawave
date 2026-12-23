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

package org.waveprotocol.box.server.waveserver;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import com.typesafe.config.ConfigFactory;

import junit.framework.TestCase;

import org.waveprotocol.box.server.common.CoreWaveletOperationSerializer;
import org.waveprotocol.box.server.persistence.memory.MemoryDeltaStore;
import org.waveprotocol.wave.federation.Proto.ProtocolSignedDelta;
import org.waveprotocol.wave.model.document.operation.impl.DocOpBuilder;
import org.waveprotocol.wave.model.document.operation.impl.DocOpUtil;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.operation.wave.AddParticipant;
import org.waveprotocol.wave.model.operation.wave.BlipContentOperation;
import org.waveprotocol.wave.model.operation.wave.WaveletBlipOperation;
import org.waveprotocol.wave.model.operation.wave.WaveletDelta;
import org.waveprotocol.wave.model.operation.wave.WaveletOperation;
import org.waveprotocol.wave.model.operation.wave.WaveletOperationContext;
import org.waveprotocol.wave.model.version.HashedVersion;
import org.waveprotocol.wave.model.wave.ParticipantId;

import java.util.ArrayDeque;
import java.util.concurrent.Executor;

/** A delayed commit must not evict the writer that already accepted the next edit. */
public class ConsecutiveWaveletEditTest extends TestCase {
  private static final String DOMAIN = "example.com";
  private static final WaveletName NAME = WaveletName.of(
      WaveId.of(DOMAIN, "w+edits"), WaveletId.of(DOMAIN, "conv+root"));
  private static final ParticipantId USER = ParticipantId.ofUnsafe("author@" + DOMAIN);
  private static final WaveletOperationContext CONTEXT = new WaveletOperationContext(USER, 0, 1);
  private static final String BLIP = "b+text";

  public void testDelayedCommitDoesNotLoseNextAcceptedEdit() throws Exception {
    MemoryDeltaStore store = new MemoryDeltaStore();
    Executor direct = MoreExecutors.directExecutor();
    ArrayDeque<Runnable> writes = new ArrayDeque<>();
    ArrayDeque<Runnable> commits = new ArrayDeque<>();
    WaveletNotificationSubscriber subscriber = mock(WaveletNotificationSubscriber.class);
    CertificateManager certificates = mock(CertificateManager.class);
    when(certificates.getLocalDomains()).thenReturn(ImmutableSet.of(DOMAIN));
    WaveMap map = new WaveMap(new DeltaStoreBasedSnapshotStore(store, null), subscriber,
        (listener, name, domain) -> new LocalWaveletContainerImpl(name, listener,
            WaveServerModule.loadWaveletState(direct, store, null, 0, name, writes::add),
            domain, commits::add),
        (listener, name, domain) -> new RemoteWaveletContainerImpl(name, listener,
            WaveServerModule.loadWaveletState(direct, store, null, 0, name, writes::add),
            commits::add),
        DOMAIN, ConfigFactory.parseMap(ImmutableMap.of(
            "core.wave_cache_size", 1000, "core.wave_cache_expire", "60m")), direct, certificates);
    MemoryPerUserWaveViewHandlerImpl views = new MemoryPerUserWaveViewHandlerImpl(map);
    doAnswer(call -> {
      views.waveletCommitted(call.getArgument(0), call.getArgument(1));
      return null;
    }).when(subscriber).waveletCommitted(any(), any(), any());

    HashedVersion zero = map.getOrCreateLocalWavelet(NAME).getLastCommittedVersion();
    HashedVersion initial = submit(map, zero, new AddParticipant(CONTEXT, USER));
    writes.remove().run();
    commits.remove().run();
    map.unloadAllWavelets();

    // Warm the persisted document through the generic read path used by search.
    assertEquals(initial, map.getWavelet(NAME).getLastCommittedVersion());
    HashedVersion first = submit(map, initial, append(0, "a"));
    writes.remove().run();
    HashedVersion second = submit(map, first, append(1, "b"));
    // The first callback runs after the second acknowledgement but before its durable write.
    commits.remove().run();
    assertEquals(first, map.getLocalWavelet(NAME).getLastCommittedVersion());
    writes.remove().run();
    HashedVersion third = submit(map, second, append(2, "c"));
    writes.remove().run();
    commits.remove().run();
    commits.remove().run();

    map.unloadAllWavelets();
    LocalWaveletContainer reopened = map.getLocalWavelet(NAME);
    assertEquals(third, reopened.getLastCommittedVersion());
    assertEquals("abc", DocOpUtil.toXmlString(
        reopened.copyWaveletData().getDocument(BLIP).getContent().asOperation()));
  }

  private static WaveletOperation append(int length, String text) {
    DocOpBuilder builder = new DocOpBuilder();
    if (length > 0) {
      builder.retain(length);
    }
    return new WaveletBlipOperation(BLIP,
        new BlipContentOperation(CONTEXT, builder.characters(text).build()));
  }

  private static HashedVersion submit(WaveMap map, HashedVersion base, WaveletOperation op)
      throws Exception {
    WaveletDelta delta = new WaveletDelta(USER, base, ImmutableList.of(op));
    ProtocolSignedDelta signed = ProtocolSignedDelta.newBuilder()
        .setDelta(CoreWaveletOperationSerializer.serialize(delta).toByteString()).build();
    return map.getOrCreateLocalWavelet(NAME).submitRequest(NAME, signed).getResultingVersion();
  }
}
