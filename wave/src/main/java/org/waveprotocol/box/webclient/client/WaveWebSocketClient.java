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

package org.waveprotocol.box.webclient.client;

import static org.waveprotocol.wave.communication.gwt.JsonHelper.getPropertyAsInteger;
import static org.waveprotocol.wave.communication.gwt.JsonHelper.getPropertyAsObject;
import static org.waveprotocol.wave.communication.gwt.JsonHelper.getPropertyAsString;
import static org.waveprotocol.wave.communication.gwt.JsonHelper.setPropertyAsInteger;
import static org.waveprotocol.wave.communication.gwt.JsonHelper.setPropertyAsObject;
import static org.waveprotocol.wave.communication.gwt.JsonHelper.setPropertyAsString;

import org.waveprotocol.wave.model.util.Preconditions;
import com.google.gwt.user.client.Cookies;

import org.waveprotocol.box.common.comms.jso.ProtocolAuthenticateJsoImpl;
import org.waveprotocol.box.common.comms.jso.ProtocolOpenRequestJsoImpl;
import org.waveprotocol.box.common.comms.jso.ProtocolSubmitRequestJsoImpl;
import org.waveprotocol.box.common.comms.jso.ProtocolSubmitResponseJsoImpl;
import org.waveprotocol.box.common.comms.jso.ProtocolWaveletUpdateJsoImpl;
import org.waveprotocol.wave.client.events.ClientEvents;
import org.waveprotocol.wave.client.events.Log;
import org.waveprotocol.wave.client.events.NetworkStatusEvent;
import org.waveprotocol.wave.client.events.NetworkStatusEvent.ConnectionStatus;
import org.waveprotocol.wave.communication.gwt.JsonMessage;
import org.waveprotocol.wave.communication.json.JsonException;
import org.waveprotocol.wave.model.util.CollectionUtils;
import org.waveprotocol.wave.model.util.IntMap;

import java.util.Map;
import java.util.Queue;
import org.waveprotocol.box.stat.Timer;
import org.waveprotocol.box.stat.Timing;


/**
 * Wrapper around WebSocket that handles the Wave client-server protocol.
 */
public class WaveWebSocketClient implements WaveSocket.WaveSocketCallback {
  private static final Log LOG = Log.get(WaveWebSocketClient.class);
  private static final String JETTY_SESSION_TOKEN_NAME = "JSESSIONID";

  /** Base delay for exponential backoff (1 second). */
  private static final int RECONNECT_BASE_MS = 1000;

  /** Maximum delay between reconnection attempts (30 seconds). */
  private static final int RECONNECT_MAX_MS = 30000;
  /** How long the server may stay silent while a submit waits for a response. */
  private static final int RESPONSE_TIMEOUT_MS = 20000;

  /**
   * Envelope for delivering arbitrary messages. Each envelope has a sequence
   * number and a message. The format must match the format used in the server's
   * WebSocketChannel.
   * <p>
   * Note that this message can not be described by a protobuf, because it
   * contains an arbitrary protobuf, which breaks the protobuf typing rules.
   */
  private static final class MessageWrapper extends JsonMessage {
    static MessageWrapper create(int seqno, String type, JsonMessage message) {
      MessageWrapper wrapper = JsonMessage.createJsonMessage().cast();
      setPropertyAsInteger(wrapper, "sequenceNumber", seqno);
      setPropertyAsString(wrapper, "messageType", type);
      setPropertyAsObject(wrapper, "message", message);
      return wrapper;
    }

    @SuppressWarnings("unused") // GWT requires an explicit protected ctor
    protected MessageWrapper() {
      super();
    }

    int getSequenceNumber() {
      return getPropertyAsInteger(this, "sequenceNumber");
    }

    String getType() {
      return getPropertyAsString(this, "messageType");
    }

    <T extends JsonMessage> T getPayload() {
      return getPropertyAsObject(this, "message").<T>cast();
    }
  }

  private WaveSocket socket;
  private final IntMap<SubmitResponseCallback> submitRequestCallbacks;

  /**
   * Lifecycle of a socket is:
   *   (CONNECTING &#8594; CONNECTED &#8594; DISCONNECTED)&#8727;
   */
  private enum ConnectState {
    CONNECTED, CONNECTING, DISCONNECTED
  }

  private ConnectState connected = ConnectState.DISCONNECTED;

  /**
   * Monotonically increasing counter incremented each time a new WaveSocket is
   * created. Each socket's callback captures its generation at creation time
   * and guards all callbacks with {@code gen == socketGeneration}. This
   * prevents stale {@code onclose} / {@code onopen} events fired by an old
   * socket (e.g. Android Chrome's delayed onclose after a server deploy) from
   * corrupting the connection state of the newly-established socket.
   */
  private int socketGeneration = 0;
  private WaveWebSocketCallback callback;
  private int sequenceNo;

  /** Runs while submits wait for a response; null otherwise. */
  private com.google.gwt.user.client.Timer responseTimer;

  private final Queue<JsonMessage> messages = CollectionUtils.createQueue();

  /** Open requests among {@link #messages}, by wave id. */
  private final Map<String, JsonMessage> queuedOpens = CollectionUtils.newHashMap();

  private boolean connectedAtLeastOnce = false;
  private long connectTry = 0;
  /** Timestamp (ms) of the most recent successful reconnect; 0 if never reconnected. */
  private long lastReconnectTimeMs = 0;
  private boolean reconnectScheduled = false;
  private com.google.gwt.user.client.Timer reconnectTimer;
  private final String urlBase;

  public WaveWebSocketClient(boolean websocketNotAvailable, String urlBase) {
    this.urlBase = urlBase;
    submitRequestCallbacks = CollectionUtils.createIntMap();
    if (websocketNotAvailable) {
    	ClientEvents.get().fireEvent(new NetworkStatusEvent(ConnectionStatus.NEVER_CONNECTED));
    	throw new RuntimeException("Websocket is not available");
    }
    socket = createSocket();
  }

  /**
   * Attaches the handler for incoming messages. Once the client's workflow has
   * been fixed, this callback attachment will become part of
   * {@link #connect()}.
   */
  public void attachHandler(WaveWebSocketCallback callback) {
    Preconditions.checkState(this.callback == null, "this.callback == null");
    Preconditions.checkArgument(callback != null, "callback != null");
    this.callback = callback;
  }

  /**
   * Disconnects the underlying WebSocket. This triggers {@link #onDisconnect()}
   * which fires a DISCONNECTED network status event and schedules a reconnect.
   * Used to force a graceful reconnect when a fatal protocol error is detected.
   */
  public void disconnect() {
    if (connected != ConnectState.DISCONNECTED) {
      socket.disconnect();
    }
  }

  /**
   * Opens this connection.
   */
  public void connect() {
    if (attemptReconnect()) {
      scheduleReconnect();
    }
  }

  @Override
  public void onConnect() {
    boolean wasReconnection = connectedAtLeastOnce;
    resetReconnectStateAfterConnect();
    if (wasReconnection) {
      lastReconnectTimeMs = System.currentTimeMillis();
    }

    // Sends the session cookie to the server via an RPC to work around browser bugs.
    // See: http://code.google.com/p/wave-protocol/issues/detail?id=119
    String token = Cookies.getCookie(JETTY_SESSION_TOKEN_NAME);
    if (token != null) {
      ProtocolAuthenticateJsoImpl auth = ProtocolAuthenticateJsoImpl.create();
      auth.setToken(token);
      send(MessageWrapper.create(sequenceNo++, "ProtocolAuthenticate", auth));
    }

    // Flush queued messages.
    while (!messages.isEmpty() && connected == ConnectState.CONNECTED) {
      send(messages.poll());
    }
    queuedOpens.clear();

    ConnectionStatus status = wasReconnection
        ? ConnectionStatus.RECONNECTED : ConnectionStatus.CONNECTED;
    ClientEvents.get().fireEvent(new NetworkStatusEvent(status));
  }

  @Override
  public void onDisconnect() {
    connected = ConnectState.DISCONNECTED;
    // The responses were lost with the connection. Reopened waves find out what
    // the server has applied and submit the rest again.
    submitRequestCallbacks.clear();
    cancelResponseTimer();
    ClientEvents.get().fireEvent(new NetworkStatusEvent(ConnectionStatus.DISCONNECTED));
    cancelReconnectTimer();
    // Create a fresh socket for the next reconnect attempt since browsers
    // do not allow reusing a closed WebSocket object.
    socket = createSocket();
    scheduleReconnect();
  }

  /**
   * Creates a new {@link WaveSocket} bound to a per-socket generation number.
   * <p>
   * Each call increments {@link #socketGeneration}. The socket's callback
   * checks that its captured generation still matches the current value before
   * forwarding any event. This prevents stale callbacks from old sockets
   * (e.g. Android Chrome's delayed {@code onclose} that fires after the new
   * socket's {@code onopen}) from mutating connection state.
   */
  WaveSocket createSocket() {
    final int gen = ++socketGeneration;
    return createSocketWithCallback(new WaveSocket.WaveSocketCallback() {
      @Override public void onConnect() {
        if (gen == socketGeneration) WaveWebSocketClient.this.onConnect();
      }
      @Override public void onDisconnect() {
        if (gen == socketGeneration) WaveWebSocketClient.this.onDisconnect();
      }
      @Override public void onMessage(String message) {
        if (gen == socketGeneration) WaveWebSocketClient.this.onMessage(message);
      }
    });
  }

  /**
   * Creates a {@link WaveSocket} using the provided callback. Extracted from
   * {@link #createSocket()} so that tests can override this single method to
   * supply a fake socket while still exercising the generation-gated callback
   * logic in {@link #createSocket()}.
   */
  WaveSocket createSocketWithCallback(WaveSocket.WaveSocketCallback socketCallback) {
    return WaveSocketFactory.create(urlBase, socketCallback);
  }

  @Override
  public void onMessage(final String message) {
    LOG.info("received JSON message " + message);
    if (responseTimer != null) {
      // The connection is alive, wait for the full time again.
      startResponseTimer();
    }
    Timer timer = Timing.start("deserialize message");
    MessageWrapper wrapper;
    try {
      wrapper = MessageWrapper.parse(message);
    } catch (JsonException e) {
      LOG.severe("invalid JSON message " + message, e);
      return;
    } finally {
      Timing.stop(timer);
    }
    String messageType = wrapper.getType();
    if ("ProtocolWaveletUpdate".equals(messageType)) {
      if (callback != null) {
        callback.onWaveletUpdate(wrapper.<ProtocolWaveletUpdateJsoImpl>getPayload());
      }
    } else if ("ProtocolSubmitResponse".equals(messageType)) {
      int seqno = wrapper.getSequenceNumber();
      SubmitResponseCallback callback = submitRequestCallbacks.get(seqno);
      if (callback != null) {
        submitRequestCallbacks.remove(seqno);
        if (submitRequestCallbacks.isEmpty()) {
          cancelResponseTimer();
        }
        callback.run(wrapper.<ProtocolSubmitResponseJsoImpl>getPayload());
      }
    }
  }

  public void submit(ProtocolSubmitRequestJsoImpl message, SubmitResponseCallback callback) {
    int submitId = sequenceNo++;
    submitRequestCallbacks.put(submitId, callback);
    send(MessageWrapper.create(submitId, "ProtocolSubmitRequest", message));
    if (responseTimer == null) {
      startResponseTimer();
    }
  }

  /**
   * Watches for a connection that is dead although the browser still reports it
   * as open, e.g. because a phone has slept or changed networks.
   */
  private void startResponseTimer() {
    cancelResponseTimer();
    responseTimer = new com.google.gwt.user.client.Timer() {
      @Override
      public void run() {
        onResponseTimeout();
      }
    };
    responseTimer.schedule(RESPONSE_TIMEOUT_MS);
  }

  private void cancelResponseTimer() {
    if (responseTimer != null) {
      responseTimer.cancel();
      responseTimer = null;
    }
  }

  void onResponseTimeout() {
    responseTimer = null;
    if (connected == ConnectState.CONNECTED && !submitRequestCallbacks.isEmpty()) {
      LOG.info("No response to a submit in " + RESPONSE_TIMEOUT_MS + "ms, reconnecting");
      WaveSocket deadSocket = socket;
      // Do not wait for the close event, which can take a minute on a dead
      // connection. This replaces the socket, so the late event is ignored.
      onDisconnect();
      deadSocket.disconnect();
    }
  }

  public void open(ProtocolOpenRequestJsoImpl message) {
    JsonMessage request = MessageWrapper.create(sequenceNo++, "ProtocolOpenRequest", message);
    if (connected != ConnectState.CONNECTED) {
      // Only the latest request for a wave has a stream waiting for the answer.
      JsonMessage superseded = queuedOpens.put(message.getWaveId(), request);
      if (superseded != null) {
        messages.remove(superseded);
      }
    }
    send(request);
  }

  /** Whether messages are sent right away rather than queued. */
  public boolean isConnected() {
    return connected == ConnectState.CONNECTED;
  }

  private void send(JsonMessage message) {
    switch (connected) {
      case CONNECTED:
        Timer timing = Timing.start("serialize message");
        String json;
        try {
          json = message.toJson();
        } finally {
          Timing.stop(timing);
        }
        LOG.info("Sending JSON data " + json);
        socket.sendMessage(json);
        break;
      default:
        messages.add(message);
    }
  }

  private void scheduleReconnect() {
    if (!reconnectScheduled) {
      reconnectScheduled = true;
      int delayMs = getReconnectDelay();
      LOG.info("Scheduling reconnect attempt " + connectTry + " in " + delayMs + "ms");
      reconnectTimer = createReconnectTimer();
      reconnectTimer.schedule(delayMs);
    }
  }

  /**
   * Computes the reconnection delay using exponential backoff with jitter.
   * Delay = min(BASE * 2^attempt, MAX) + random jitter (0-20% of delay).
   */
  int getReconnectDelay() {
    double exponential = RECONNECT_BASE_MS * Math.pow(2, Math.min(connectTry, 14));
    int delay = (int) Math.min(exponential, RECONNECT_MAX_MS);
    // Add up to 20% jitter to prevent thundering herd on server restart
    int jitter = (int) (delay * 0.2 * Math.random());
    return delay + jitter;
  }

  void resetReconnectStateAfterConnect() {
    connected = ConnectState.CONNECTED;
    connectedAtLeastOnce = true;
    connectTry = 0;
    cancelReconnectTimer();
  }

  boolean attemptReconnect() {
    boolean keepScheduled = true;
    if (connected == ConnectState.CONNECTED) {
      cancelReconnectTimer();
      keepScheduled = false;
    } else if (connected == ConnectState.DISCONNECTED) {
      connectTry++;
      LOG.info("Attempting to reconnect (attempt " + connectTry + ")");
      connected = ConnectState.CONNECTING;
      ClientEvents.get().fireEvent(
          new NetworkStatusEvent(ConnectionStatus.RECONNECTING));
      socket.connect();
    }
    return keepScheduled;
  }

  com.google.gwt.user.client.Timer createReconnectTimer() {
    return new com.google.gwt.user.client.Timer() {
      @Override
      public void run() {
        reconnectScheduled = false;
        reconnectTimer = null;
        if (attemptReconnect()) {
          scheduleReconnect();
        }
      }
    };
  }

  private void cancelReconnectTimer() {
    if (reconnectTimer != null) {
      reconnectTimer.cancel();
      reconnectTimer = null;
    }
    reconnectScheduled = false;
  }

  /**
   * Returns true if the socket reconnected within the last 10 seconds.
   * Used by ErrorHandler to detect uncaught exceptions that are likely
   * caused by a failed post-reconnect re-sync, warranting a clean reload.
   */
  public boolean wasRecentlyReconnected() {
    return lastReconnectTimeMs > 0
        && (System.currentTimeMillis() - lastReconnectTimeMs) < 10_000;
  }

}
