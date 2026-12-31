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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.typesafe.config.ConfigFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import org.junit.Test;

public final class RobotsServletTest {

  @Test
  public void sitemapLineUsesConfiguredPublicUrlNotBindAddress() throws Exception {
    RobotsServlet servlet = new RobotsServlet(ConfigFactory.parseString(
        "core.public_url = \"https://supawave.ai\"\n"
            + "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = false\n"));
    String body = getRobots(servlet);
    assertTrue(body.contains("Sitemap: https://supawave.ai/sitemap.xml"));
    assertFalse(body.contains("0.0.0.0"));
  }

  @Test
  public void sitemapLineNeverEmitsWildcardBindAddress() throws Exception {
    RobotsServlet servlet = new RobotsServlet(ConfigFactory.parseString(
        "core.http_frontend_addresses = [\"0.0.0.0:9898\"]\n"
            + "security.enable_ssl = false\n"));
    String body = getRobots(servlet);
    assertFalse(body.contains("0.0.0.0"));
    assertTrue(body.contains("Sitemap: http://wave.example.test/sitemap.xml"));
  }

  @Test
  public void disallowsOnlyRobotManagementPathsWithinApi() throws Exception {
    RobotsServlet servlet = new RobotsServlet(ConfigFactory.parseString(
        "core.public_url = \"https://supawave.ai\""));
    List<String> rules = getRobots(servlet).lines().toList();
    assertTrue(rules.contains("Disallow: /api/robots$"));
    assertTrue(rules.contains("Disallow: /api/robots?"));
    assertTrue(rules.contains("Disallow: /api/robots/"));
    assertFalse(rules.contains("Disallow: /api/robots"));
    assertFalse(rules.contains("Disallow: /api/"));
    assertFalse(rules.contains("Disallow: /api"));
    assertFalse(rules.contains("Disallow: /api-docs"));
  }

  private static String getRobots(RobotsServlet servlet) throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    HttpServletResponse response = mock(HttpServletResponse.class);
    StringWriter writer = new StringWriter();
    when(response.getWriter()).thenReturn(new PrintWriter(writer));
    servlet.doGet(request, response);
    verify(response).setStatus(HttpServletResponse.SC_OK);
    return writer.toString();
  }
}
