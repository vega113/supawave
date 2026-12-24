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

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListenableFutureTask;
import com.google.inject.Inject;
import com.google.inject.name.Named;
import com.typesafe.config.Config;
import org.waveprotocol.box.common.ExceptionalIterator;
import org.waveprotocol.box.server.CoreSettingsNames;
import org.waveprotocol.box.server.executor.ExecutorAnnotations.LookupExecutor;
import org.waveprotocol.box.server.persistence.PersistenceException;
import org.waveprotocol.wave.model.id.WaveId;
import org.waveprotocol.wave.model.id.WaveletId;
import org.waveprotocol.wave.model.id.WaveletName;
import org.waveprotocol.wave.model.wave.data.ObservableWaveletData;
import org.waveprotocol.wave.util.logging.Log;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * A collection of wavelets, local and remote, held in memory.
 *
 * @author soren@google.com (Soren Lassen)
 */
public class WaveMap {

  private static final Log LOG = Log.get(WaveMap.class);

  /**
   * Returns a future whose result is the ids of stored wavelets in the given wave.
   * Any failure is reported as a {@link PersistenceException}.
   */
  private static ListenableFuture<ImmutableSet<WaveletId>> lookupWavelets(
      final WaveId waveId, final WaveletStore<?> waveletStore, Executor lookupExecutor) {
    ListenableFutureTask<ImmutableSet<WaveletId>> task =
        ListenableFutureTask.create(
           new Callable<ImmutableSet<WaveletId>>() {
             @Override
             public ImmutableSet<WaveletId> call() throws PersistenceException {
               return waveletStore.lookup(waveId);
             }
           });
    lookupExecutor.execute(task);
    return task;
  }

  private final LoadingCache<WaveId, Wave> waves;
  private final WaveletStore<?> store;
  private final CertificateManager certificateManager;
  private final int maxCachedWaves;

  @Inject
  public WaveMap(final DeltaAndSnapshotStore waveletStore,
      final WaveletNotificationSubscriber notifiee,
      final LocalWaveletContainer.Factory localFactory,
      final RemoteWaveletContainer.Factory remoteFactory,
      @Named(CoreSettingsNames.WAVE_SERVER_DOMAIN) final String waveDomain,
      Config config,
      @LookupExecutor final Executor lookupExecutor,
      CertificateManager certificateManager) {

    this.store = waveletStore;
    this.certificateManager = certificateManager;
    this.maxCachedWaves = config.getInt("core.wave_cache_size");
    waves = CacheBuilder.newBuilder()
            .maximumSize(maxCachedWaves)
            .expireAfterAccess(config.getDuration("core.wave_cache_expire", TimeUnit.MINUTES), TimeUnit.MINUTES)
            .build(new CacheLoader<WaveId, Wave>() {
      @Override
      public Wave load(WaveId waveId) throws Exception {
        ListenableFuture<ImmutableSet<WaveletId>> lookedupWavelets =
          lookupWavelets(waveId, waveletStore, lookupExecutor);
        return new Wave(waveId, lookedupWavelets, notifiee, localFactory, remoteFactory, waveDomain);
      }
    });
  }

  /**
   * Loads all wavelets from storage.
   *
   * @throws WaveletStateException if storage access fails.
   */
  public void loadAllWavelets() throws WaveletStateException {
    try {
      ExceptionalIterator<WaveId, PersistenceException> itr = store.getWaveIdIterator();
      while (itr.hasNext()) {
        WaveId waveId = itr.next();
        lookupWavelets(waveId);
      }
    } catch (PersistenceException e) {
      throw new WaveletStateException("Failed to scan waves", e);
    }
  }

  /**
   * Loads the contents of all waves into the cache, unlike {@link #loadAllWavelets()},
   * which only looks up ids. Loads one wavelet at a time, so requests from users
   * can get in between. A wave that fails to load is dropped from the cache and
   * will be retried on access.
   *
   * @return the number of waves loaded
   * @throws WaveletStateException if the list of waves cannot be read
   */
  public int loadAllWaveContents() throws WaveletStateException {
    int loaded = 0;
    try {
      ExceptionalIterator<WaveId, PersistenceException> itr = store.getWaveIdIterator();
      // Loading more waves than fit would only evict the ones loaded before.
      while (itr.hasNext() && loaded < maxCachedWaves) {
        WaveId waveId = itr.next();
        try {
          for (WaveletId waveletId : lookupWavelets(waveId)) {
            WaveletContainer wavelet = getWavelet(WaveletName.of(waveId, waveletId));
            if (wavelet != null) {
              wavelet.getLastCommittedVersion(); // Waits until the wavelet is loaded.
            }
          }
          loaded++;
        } catch (WaveletStateException | RuntimeException e) {
          LOG.warning("Failed to preload wave " + waveId, e);
          invalidateWave(waveId);
        }
      }
    } catch (PersistenceException e) {
      throw new WaveletStateException("Failed to scan waves", e);
    }
    return loaded;
  }

  /**
   * Unloads all wavelets from memory.
   *
   * @throws WaveletStateException if storage access fails.
   */
  public void unloadAllWavelets() throws WaveletStateException {
    waves.asMap().clear();
  }

  public void invalidateWave(WaveId waveId) {
    if (waveId != null) {
      waves.invalidate(waveId);
    }
  }

  public WaveletContainer getCachedWavelet(WaveletName waveletName) {
    Wave wave = waves.getIfPresent(waveletName.waveId);
    if (wave == null) {
      return null;
    }
    return wave.getCachedWavelet(waveletName.waveletId, isLocal(waveletName.waveletId));
  }

  public ObservableWaveletData copyCachedWaveletDataIfLoaded(WaveletName waveletName)
      throws WaveletStateException {
    WaveletContainer wavelet = getCachedWavelet(waveletName);
    if (wavelet == null || !wavelet.isLoaded()) {
      return null;
    }
    return wavelet.copyWaveletData();
  }

  public String describeCachedWaveletLoadState(WaveletName waveletName) {
    WaveletContainer wavelet = getCachedWavelet(waveletName);
    if (wavelet == null) {
      return "state=UNCACHED";
    }
    return wavelet.describeLoadState();
  }

  /**
   * Returns defensive copy of the map that holds waves.
   */
  Map<WaveId, Wave> getWaves() {
    return ImmutableMap.copyOf(waves.asMap());
  }

  public ExceptionalIterator<WaveId, WaveServerException> getWaveIds() {
    Iterator<WaveId> inner = waves.asMap().keySet().iterator();
    return ExceptionalIterator.FromIterator.create(inner);
  }

  /**
   * Returns the ids of this wave's wavelet containers that are live in memory
   * right now, without touching storage. Complements {@link #lookupWavelets},
   * whose result is a point-in-time storage snapshot taken when the wave entry
   * was first cached: wavelets created after that moment (e.g. a wave created
   * in this process lifetime whose entry was cached during its own creation)
   * are only visible through the in-memory containers.
   *
   * <p>This method deliberately uses {@code getIfPresent} and never loads the
   * wave entry itself. Callers combining it with {@link #lookupWavelets} must
   * call {@code lookupWavelets} first — that call populates the cache entry,
   * after which this method sees its containers.
   */
  public ImmutableSet<WaveletId> getInMemoryWaveletIds(WaveId waveId) {
    Wave wave = waveId == null ? null : waves.getIfPresent(waveId);
    if (wave == null) {
      return ImmutableSet.of();
    }
    ImmutableSet.Builder<WaveletId> ids = ImmutableSet.builder();
    for (WaveletContainer container : wave) {
      ids.add(container.getWaveletName().waveletId);
    }
    return ids.build();
  }

  public ImmutableSet<WaveletId> lookupWavelets(WaveId waveId) throws WaveletStateException {
    try {
      ListenableFuture<ImmutableSet<WaveletId>> future = waves.get(waveId).getLookedupWavelets();
      return FutureUtil.getResultOrPropagateException(future, PersistenceException.class);
    } catch (PersistenceException e) {
      throw new WaveletStateException("Failed to look up wave " + waveId, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WaveletStateException("Interrupted while looking up wave " + waveId, e);
    } catch (ExecutionException ex) {
      throw new RuntimeException(ex);
    }
  }

  // A wave can contain wavelets hosted by different domains. Opening the same
  // persisted wavelet through both factories creates two independent versions.
  private boolean isLocal(WaveletId waveletId) {
    return certificateManager.getLocalDomains().contains(waveletId.getDomain());
  }

  /** Returns the authoritative container for this wavelet, or null if absent. */
  public WaveletContainer getWavelet(WaveletName waveletName) throws WaveletStateException {
    return isLocal(waveletName.waveletId)
        ? getLocalWavelet(waveletName) : getRemoteWavelet(waveletName);
  }

  public LocalWaveletContainer getLocalWavelet(WaveletName waveletName)
      throws WaveletStateException {
    try {
      return waves.get(waveletName.waveId).getLocalWavelet(waveletName.waveletId);
    } catch (ExecutionException ex) {
      throw new RuntimeException(ex);
    }
  }

  public RemoteWaveletContainer getRemoteWavelet(WaveletName waveletName)
      throws WaveletStateException {
    try {
      return waves.get(waveletName.waveId).getRemoteWavelet(waveletName.waveletId);
    } catch (ExecutionException ex) {
      throw new RuntimeException(ex);
    }
  }

  public LocalWaveletContainer getOrCreateLocalWavelet(WaveletName waveletName) {
    try {
      return waves.get(waveletName.waveId).getOrCreateLocalWavelet(waveletName.waveletId);
    } catch (ExecutionException ex) {
      throw new RuntimeException(ex);
    }
  }

  public RemoteWaveletContainer getOrCreateRemoteWavelet(WaveletName waveletName) {
    try {
      return waves.get(waveletName.waveId).getOrCreateRemoteWavelet(waveletName.waveletId);
    } catch (ExecutionException ex) {
      throw new RuntimeException(ex);
    }
  }
}
