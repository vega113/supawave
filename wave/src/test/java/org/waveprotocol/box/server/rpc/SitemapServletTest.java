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
package org.waveprotocol.box.server.rpc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.HashMultimap;
import com.typesafe.config.ConfigFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.Test;
import org.waveprotocol.box.server.waveserver.PerUserWaveViewProvider;
import org.waveprotocol.box.server.waveserver.WaveletProvider;

public final class SitemapServletTest {

  @Test
  public void staticPagesUseConfiguredPublicUrlAndOmitBindAddress() throws Exception {
    String xml = getSitemap(
        "core.public_url = \"https://supawave.ai\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = false\n");
    assertTrue(xml.contains("<loc>https://supawave.ai/</loc>"));
    assertTrue(xml.contains("<loc>https://supawave.ai/public</loc>"));
    assertTrue(xml.contains("<loc>https://supawave.ai/changelog</loc>"));
    assertTrue(xml.contains("<loc>https://supawave.ai/api-docs</loc>"));
    assertTrue(xml.contains("<loc>https://supawave.ai/terms</loc>"));
    assertTrue(xml.contains("<loc>https://supawave.ai/privacy</loc>"));
    assertTrue(xml.contains("<loc>https://supawave.ai/contact</loc>"));
    assertFalse(xml.contains("0.0.0.0"));
  }

  @Test
  public void unsetPublicUrlDoesNotEmitWildcardBindAddress() throws Exception {
    String xml = getSitemap(
        "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = false\n");
    assertFalse(xml.contains("0.0.0.0"));
    assertTrue(xml.contains("<loc>http://wave.example.test/</loc>"));
  }

  private static String getSitemap(String configText) throws Exception {
    PerUserWaveViewProvider views = mock(PerUserWaveViewProvider.class);
    when(views.retrievePerUserWaveView(any())).thenReturn(HashMultimap.create());
    SitemapServlet servlet = new SitemapServlet(
        ConfigFactory.parseString(configText),
        "supawave.ai",
        views,
        mock(WaveletProvider.class));
    HttpServletRequest request = mock(HttpServletRequest.class);
    HttpServletResponse response = mock(HttpServletResponse.class);
    StringWriter writer = new StringWriter();
    when(response.getWriter()).thenReturn(new PrintWriter(writer));
    servlet.doGet(request, response);
    return writer.toString();
  }
}
