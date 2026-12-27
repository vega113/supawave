# Public pages verification for issue 1351

Public wave previews now use the visible heading and introductory text after the existing access check. Redirect only /wave/ to /public, set configured canonicals and link to the free Threadfold beta on public pages. Legal, privacy and contact pages remain unchanged.

Closes #1351

Worktree ~/devroot/worktrees/supa-public-seo on codex/supa-public-seo
Plan docs/superpowers/plans/2026-12-27-public-seo.md

## Verification
```sh
python3 scripts/assemble-changelog.py
python3 scripts/validate-changelog.py --fragments-dir wave/config/changelog.d --changelog wave/config/changelog.json
sbt -batch 'testOnly *HtmlRendererSeoTest *ApiDocsServletTest *ChangelogServletTest *SitemapServletTest *HtmlRendererChangelogTest' 'JakartaTest / testOnly *PublicWaveSeoTest *PublicWaveBlipRendererTest'
sbt -batch prepareServerConfig 'export Runtime / fullClasspath' 'Test / compile' 'JakartaTest / compile'
sed 's/127.0.0.1:9898/127.0.0.1:19351/g' config/application.conf >config/seo1351.conf
java -Xmx1g --add-opens java.base/java.lang=ALL-UNNAMED -Dwave.server.config="$PWD/config/seo1351.conf" -Djava.util.logging.config.file="$PWD/wave/config/wiab-logging.conf" -Djava.security.auth.login.config="$PWD/wave/config/jaas.config" -cp "$(cat target/streams/runtime/fullClasspath/_global/streams/export)" org.waveprotocol.box.server.ServerMain
# In another shell
for route in /wave/ /wave/invalid /wave/supawave.ai/w+missing1351 /public /api-docs /changelog /; do curl -sS -o /dev/null -w "%{http_code} %{url_effective} %{redirect_url}\n" "http://127.0.0.1:19351$route"; done
```

Changelog validated with 424 entries. 45 tests passed across HtmlRendererSeoTest (7), ApiDocsServletTest (8), ChangelogServletTest (6), SitemapServletTest (2), HtmlRendererChangelogTest (10), PublicWaveSeoTest (8), PublicWaveBlipRendererTest (4).
Local server returned 301 to /public, 404 for both invalid and missing waves and 200 for the four public endpoints. All seven local sitemap pages had one correct canonical and the expected invitation presence. Chrome at 375 and 1366 px confirmed the link fits and receives keyboard focus. Existing horizontal overflow in API docs and changelog matched production.

Independent review and Claude review found the long single-paragraph case. Fixed it in c057b65ae and adjusted snippet exclusions in 8eb19dbe6. Claude re-review passed. No data migrations. Rollback by rerunning the previous successful Deploy workflow.
