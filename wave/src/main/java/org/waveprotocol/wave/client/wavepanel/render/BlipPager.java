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

package org.waveprotocol.wave.client.wavepanel.render;

import com.google.gwt.dom.client.Document;

import org.waveprotocol.wave.client.common.util.LogicalPanel;
import org.waveprotocol.wave.client.common.util.StringSequence;
import org.waveprotocol.wave.client.editor.content.Registries;
import org.waveprotocol.wave.client.wave.DocumentRegistry;
import org.waveprotocol.wave.client.wave.InteractiveDocument;
import org.waveprotocol.wave.client.wavepanel.view.AnchorView;
import org.waveprotocol.wave.client.util.ClientFlags;
import org.waveprotocol.wave.client.wavepanel.view.InlineThreadView;
import org.waveprotocol.wave.client.wavepanel.view.ViewIdMapper;
import org.waveprotocol.wave.client.wavepanel.view.dom.BlipMetaDomImpl;
import org.waveprotocol.wave.client.wavepanel.view.dom.BlipViewDomImpl;
import org.waveprotocol.wave.client.wavepanel.view.dom.DomAsViewProvider;
import org.waveprotocol.wave.client.wavepanel.view.dom.ModelAsViewProvider;
import org.waveprotocol.wave.client.wavepanel.view.dom.full.BlipQueueRenderer.PagingHandler;
import org.waveprotocol.wave.client.wavepanel.view.impl.BlipMetaViewImpl;
import org.waveprotocol.wave.client.wavepanel.view.impl.BlipViewImpl;
import org.waveprotocol.wave.model.conversation.ConversationBlip;

/**
 * Transfers blips between their paged in and paged out states.
 *
 */
public final class BlipPager implements PagingHandler {
  /** Fills in an existing blip view. */
  private final ShallowBlipRenderer blipPopulator;

  /** Provides access to the document implementation of a blip. */
  private final DocProvider docProvider;

  /** Interprets DOM elements as views. */
  private final DomAsViewProvider views;

  /** Get the view for a particular model */
  private final ModelAsViewProvider viewProvider;

  /** Reveals the registries to use to render a document. */
  private final DocumentRegistries registries;

  /** Logical panel for widgets in paged-in blips to attach themselves to */
  private final LogicalPanel logicalPanel;

  /** Optional hook to perform additional resource cleanup on page-out. */
  public interface ResourceCleaner {
    void cleanup(ConversationBlip blip, BlipViewDomImpl blipDom);
  }
  private ResourceCleaner resourceCleaner;

  /**
   * Maps models to implementations.
   */
  interface DocProvider {
    InteractiveDocument docOf(ConversationBlip blip);
  }

  private BlipPager(DocumentRegistries registries, ShallowBlipRenderer blipPopulator,
      DocProvider docProvider, DomAsViewProvider views, ModelAsViewProvider viewProvider,
      LogicalPanel logicalPanel) {
    this.registries = registries;
    this.blipPopulator = blipPopulator;
    this.docProvider = docProvider;
    this.views = views;
    this.viewProvider = viewProvider;
    this.logicalPanel = logicalPanel;
  }

  /**
   * Creates a pager.
   */
  public static BlipPager create(final DocumentRegistry<? extends InteractiveDocument> docRegistry,
      DocumentRegistries registries, DomAsViewProvider views, ModelAsViewProvider viewProvider,
      ShallowBlipRenderer blipPopulator, LogicalPanel logicalPanel) {
    DocProvider docProvider = new DocProvider() {
      @Override
      public InteractiveDocument docOf(ConversationBlip blip) {
        return docRegistry.get(blip);
      }
    };

    return new BlipPager(registries, blipPopulator, docProvider, views, viewProvider, logicalPanel);
  }

  /**
   * Sets an optional resource cleaner invoked during pageOut.
   */
  public void setResourceCleaner(ResourceCleaner cleaner) {
    this.resourceCleaner = cleaner;
  }

  /**
   * Moves all the inline replies of a blip to their default-anchor locations.
   */
  private void saveInlineReplies(BlipMetaDomImpl metaDom) {
    if (metaDom == null) {
      return;
    }
    // Iteration is done via ids, in order to identify the thread to get the
    // inline -> default location mapping.

    StringSequence inlineLocators = metaDom.getInlineLocators();
    if (inlineLocators == null) {
      return;
    }
    String inlineId = inlineLocators.getFirst();
    while (inlineId != null) {
      AnchorView inlineUi = views.asAnchor(Document.get().getElementById(inlineId));
      if (inlineUi == null) {
        inlineId = inlineLocators.getNext(inlineId);
        continue;
      }
      InlineThreadView threadUi = inlineUi.getThread();
      if (threadUi != null) {
        // Move to default location.
        String defaultId = ViewIdMapper.defaultOfInlineAnchor(inlineId);
        AnchorView defaultUi = views.asAnchor(Document.get().getElementById(defaultId));
        if (defaultUi != null) {
          inlineUi.detach(threadUi);
          defaultUi.attach(threadUi);
        }
      }

      inlineId = inlineLocators.getNext(inlineId);
    }
  }

  @SuppressWarnings("unchecked")
  @Override
  public void pageIn(ConversationBlip blip) {
    BlipViewImpl<BlipViewDomImpl> blipUi =
        (BlipViewImpl<BlipViewDomImpl>) viewProvider.getBlipView(blip);
    if (blipUi != null) {
      BlipViewDomImpl blipDom = blipUi.getIntrinsic();
      if (blipDom != null && blipDom.getElement() != null) {
        // Clear placeholder before rendering if dynamic rendering is enabled
        if (Boolean.TRUE.equals(ClientFlags.get().enableDynamicRendering())) {
          RenderUtil.removeClassIfPresent(blipDom.getElement(), "placeholder");
        }
      }
      BlipMetaDomImpl metaDom =
          ((BlipMetaViewImpl<BlipMetaDomImpl>) blipUi.getMeta()).getIntrinsic();
      if (metaDom == null) {
        return;
      }
      InteractiveDocument doc = docProvider.docOf(blip);
      if (doc != null && doc.isBeingEdited()) {
        // A new blip is still queued for rendering when its editor opens. Rendering it
        // again would take the editor out of the page, losing the focus (and on phones
        // the keyboard with it), and detach the editor from the document.
        blipPopulator.render(blip, metaDom);
        return;
      }
      Registries r = registries.get(blip);

      saveInlineReplies(metaDom);

      metaDom.clearContent();
      if (doc != null) {
        doc.startRendering(r, logicalPanel);
        if (doc.getDocument() != null && doc.getDocument().getFullContentView() != null
            && doc.getDocument().getFullContentView().getDocumentElement() != null) {
          metaDom.setContent(
              doc.getDocument().getFullContentView().getDocumentElement().getImplNodelet());
        }
      }
      blipPopulator.render(blip, metaDom);
    }
  }

  @SuppressWarnings("unchecked")
  @Override
  public void pageOut(ConversationBlip blip) {
    BlipViewImpl<BlipViewDomImpl> blipUi =
        (BlipViewImpl<BlipViewDomImpl>) viewProvider.getBlipView(blip);
    if (blipUi != null) {
      InteractiveDocument doc = docProvider.docOf(blip);
      if (doc != null && doc.isBeingEdited()) {
        // Never take a blip away from under its editor, e.g. when it is scrolled out of view.
        return;
      }
      BlipViewDomImpl blipDom = blipUi.getIntrinsic();
      if (blipDom != null && blipDom.getElement() != null) {
        // Add placeholder visual when paging out, to keep layout stable
        if (Boolean.TRUE.equals(ClientFlags.get().enableDynamicRendering())) {
          RenderUtil.addClassIfAbsent(blipDom.getElement(), "placeholder");
        }
      }
      BlipMetaDomImpl metaDom =
          ((BlipMetaViewImpl<BlipMetaDomImpl>) blipUi.getMeta()).getIntrinsic();

      if (resourceCleaner != null) {
        resourceCleaner.cleanup(blip, blipDom);
      }
      if (doc != null) {
        doc.stopRendering();
      }
      if (metaDom != null) {
        metaDom.clearContent();
      }
    }
  }
}
