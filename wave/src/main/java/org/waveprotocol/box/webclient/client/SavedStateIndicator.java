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

import com.google.gwt.core.client.GWT;
import com.google.gwt.dom.client.Element;

import org.waveprotocol.box.webclient.client.i18n.SavedStateMessages;
import org.waveprotocol.wave.client.scheduler.Scheduler;
import org.waveprotocol.wave.client.scheduler.SchedulerInstance;
import org.waveprotocol.wave.client.scheduler.TimerService;
import org.waveprotocol.wave.client.widget.toast.ToastNotification;
import org.waveprotocol.wave.concurrencycontrol.common.UnsavedDataListener;
import org.waveprotocol.wave.concurrencycontrol.common.UnsavedDataListenerFactory;
import org.waveprotocol.wave.concurrencycontrol.common.WaveletSavingStateTracker;
import org.waveprotocol.wave.model.id.WaveletId;

import java.util.logging.Logger;

/**
 * Simple saved state indicator.
 *
 * <p>In addition to updating the topbar icon, this indicator shows a
 * persistent toast notification when there is unsaved data and nothing has
 * been saved for more than {@link #UNSAVED_WARNING_DELAY_MS} milliseconds.
 * The toast auto-dismisses as soon as something is saved.
 *
 * @author danilatos@google.com (Daniel Danilatos)
 * @author yurize@apache.org (Yuri Zelikov)
 */
public class SavedStateIndicator implements UnsavedDataListener, UnsavedDataListenerFactory {

  private static final Logger LOG = Logger.getLogger(SavedStateIndicator.class.getName());
  private static final SavedStateMessages messages = GWT.create(SavedStateMessages.class);

  private enum SavedState {
    SAVED(messages.saved()),
    UNSAVED(messages.unsaved());

    final String message;

    private SavedState(String message) {
      this.message = message;
    }
  }

  private static final int UPDATE_DELAY_MS = 300;

  /** Delay before showing the "taking longer than usual" notification. */
  private static final int UNSAVED_WARNING_DELAY_MS = 5000;

  /** Persistent-toast id so we can dismiss the correct one. */
  private static final String UNSAVED_TOAST_ID = "unsaved-slow";
  private static final WaveletId DEFAULT_WAVELET_ID =
      WaveletId.of("example.com", "conv+saved-state");

  private final Scheduler.Task updateTask = new Scheduler.Task() {
    @Override
    public void execute() {
      updateDisplay();
    }
  };

  /** Timer that fires when the unsaved state has exceeded the warning threshold. */
  private final Scheduler.Task unsavedWarningTask = new Scheduler.Task() {
    @Override
    public void execute() {
      if (currentSavedState == SavedState.UNSAVED && !unsavedWarningShown) {
        unsavedWarningShown = true;
        ToastNotification.showPersistent(
            UNSAVED_TOAST_ID,
            messages.unsavedWarning(),
            ToastNotification.Level.INFO);
      }
    }
  };

  private final Element element;
  private final TimerService scheduler;
  private final WaveletSavingStateTracker stateTracker;
  private final UnsavedDataListener defaultListener;

  private SavedState visibleSavedState = SavedState.SAVED;
  private SavedState currentSavedState = SavedState.SAVED;

  /**
   * Whether the unsaved-warning toast is shown. Reset when something is saved.
   */
  private boolean unsavedWarningShown;

  /** Cloud-check SVG icon for saved state (white on dark topbar; dot shows state). */
  private static final String SAVED_ICON_SVG =
      "<svg viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"white\" stroke-width=\"1.8\""
          + " stroke-linecap=\"round\" stroke-linejoin=\"round\" style=\"width:20px;height:20px;\">"
          + "<path d=\"M18 10h-1.26A8 8 0 1 0 9 20h9a5 5 0 0 0 0-10z\"/>"
          + "<path d=\"M9 15l2 2 4-4\" stroke-width=\"2\"/>"
          + "</svg>";

  /** Cloud-upload SVG icon for unsaved/saving state (white on dark topbar; dot shows state). */
  private static final String UNSAVED_ICON_SVG =
      "<svg viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"white\" stroke-width=\"1.8\""
          + " stroke-linecap=\"round\" stroke-linejoin=\"round\""
          + " style=\"width:20px;height:20px;\" class=\"saving-icon\">"
          + "<path d=\"M18 10h-1.26A8 8 0 1 0 9 20h9a5 5 0 0 0 0-10z\"/>"
          + "<path d=\"M12 18v-6m-3 3l3-3 3 3\" stroke-width=\"2\"/>"
          + "</svg>";

  private static final String UNSAVED_HTML = UNSAVED_ICON_SVG;
  private static final String SAVED_HTML = SAVED_ICON_SVG;

  public SavedStateIndicator(Element element) {
    this.element = element;
    if (element == null) {
      LOG.warning("SavedStateIndicator: element is null, indicator will not display");
    }
    this.scheduler = SchedulerInstance.getLowPriorityTimer();
    this.stateTracker = new WaveletSavingStateTracker(
        new WaveletSavingStateTracker.OverallStateListener() {
          @Override
          public void onStateChanged(boolean hasUnsavedData) {
            setSavedState(hasUnsavedData ? SavedState.UNSAVED : SavedState.SAVED);
            maybeUpdateDisplay();
          }

          @Override
          public void onProgress() {
            restartUnsavedWarning();
          }
        });
    this.defaultListener = stateTracker.create(DEFAULT_WAVELET_ID);
    // Initial display is already correct (SAVED), no need to schedule immediate update.
  }

  private void maybeUpdateDisplay() {
    if (element == null) {
      return;
    }
    if (needsUpdating()) {
      switch (currentSavedState) {
        case SAVED:
          scheduler.scheduleDelayed(updateTask, UPDATE_DELAY_MS);
          break;
        case UNSAVED:
          // Show unsaved state immediately so users see feedback.
          scheduler.cancel(updateTask);
          updateDisplay();
          break;
        default:
          throw new AssertionError("unknown " + currentSavedState);
      }
    } else {
      scheduler.cancel(updateTask);
    }
  }

  private boolean needsUpdating() {
    return visibleSavedState != currentSavedState;
  }

  private void updateDisplay() {
    if (element == null) {
      return;
    }
    visibleSavedState = currentSavedState;
    String innerHtml = visibleSavedState == SavedState.SAVED ? SAVED_HTML : UNSAVED_HTML;
    String tooltip = visibleSavedState == SavedState.SAVED
        ? messages.saved() : messages.unsaved();
    String stateClass = visibleSavedState == SavedState.SAVED ? "saved" : "saving";
    element.setInnerHTML(innerHtml);
    element.setTitle(tooltip);
    element.setClassName("topbar-icon " + stateClass);
  }

  @Override
  public void onUpdate(UnsavedDataInfo unsavedDataInfo) {
    defaultListener.onUpdate(unsavedDataInfo);
  }

  @Override
  public void onClose(boolean everythingCommitted) {
    defaultListener.onClose(everythingCommitted);
  }

  @Override
  public UnsavedDataListener create(WaveletId waveletId) {
    return stateTracker.create(waveletId);
  }

  @Override
  public void destroy(WaveletId waveletId) {
    stateTracker.destroy(waveletId);
  }

  // ---- Unsaved-warning timer management ----

  /**
   * Transitions to the given saved state, managing the unsaved-warning timer
   * and persistent toast as needed.
   */
  private void setSavedState(SavedState newState) {
    SavedState previousState = currentSavedState;
    currentSavedState = newState;

    if (newState == SavedState.UNSAVED && previousState == SavedState.SAVED) {
      // Entering unsaved state -- start the warning timer.
      restartUnsavedWarning();
    } else if (newState == SavedState.SAVED && previousState == SavedState.UNSAVED) {
      // Returning to saved state -- cancel timer and dismiss any visible toast.
      clearUnsavedWarning();
    }
  }

  /**
   * Warns after a delay from now. Someone who types without a pause has unsaved
   * data all the time, so it is the time since the last save that matters.
   */
  private void restartUnsavedWarning() {
    clearUnsavedWarning();
    scheduler.scheduleDelayed(unsavedWarningTask, UNSAVED_WARNING_DELAY_MS);
  }

  private void clearUnsavedWarning() {
    scheduler.cancel(unsavedWarningTask);
    if (unsavedWarningShown) {
      ToastNotification.dismissPersistent(UNSAVED_TOAST_ID);
    }
    unsavedWarningShown = false;
  }
}
