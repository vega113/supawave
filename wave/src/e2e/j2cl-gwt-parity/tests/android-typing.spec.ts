import { test, expect, CDPSession, Locator, Page } from "@playwright/test";
import { freshCredentials, registerAndSignIn } from "../fixtures/testUser";
import { GwtPage } from "../pages/GwtPage";

// Typing in the GWT editor the way Android soft keyboards do it: key events carry
// no key (code 229), and text arrives as compositions, as plain commits, or both.
// Chrome's DevTools protocol produces the same event streams without a phone.

const BASE_URL = process.env.WAVE_E2E_BASE_URL ?? "http://127.0.0.1:9900";

test.use({
  userAgent:
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
    "Chrome/146.0.0.0 Mobile Safari/537.36",
  viewport: { width: 360, height: 740 },
  hasTouch: true,
  isMobile: true
});

class SoftKeyboard {
  private composing = "";

  constructor(private readonly cdp: CDPSession) {}

  private async key(type: "rawKeyDown" | "keyUp", commands?: string[]) {
    await this.cdp.send("Input.dispatchKeyEvent", {
      type,
      windowsVirtualKeyCode: 229,
      key: "Unidentified",
      commands
    });
  }

  async compose(text: string) {
    this.composing = text;
    await this.key("rawKeyDown");
    await this.cdp.send("Input.imeSetComposition", {
      text,
      selectionStart: text.length,
      selectionEnd: text.length
    });
    await this.key("keyUp");
  }

  async finishComposing() {
    await this.cdp.send("Input.insertText", { text: this.composing });
    this.composing = "";
  }

  async commit(text: string) {
    this.composing = "";
    await this.key("rawKeyDown");
    await this.cdp.send("Input.insertText", { text });
    await this.key("keyUp");
  }

  async deleteBackward() {
    await this.key("rawKeyDown", ["deleteBackward"]);
    await this.key("keyUp");
  }

  async deleteForward() {
    await this.key("rawKeyDown", ["deleteForward"]);
    await this.key("keyUp");
  }

  async moveLeft() {
    await this.key("rawKeyDown", ["moveBackward"]);
    await this.key("keyUp");
  }

  async enter() {
    for (const type of ["keyDown", "keyUp"] as const) {
      await this.cdp.send("Input.dispatchKeyEvent", {
        type,
        windowsVirtualKeyCode: 13,
        key: "Enter",
        code: "Enter",
        text: type === "keyDown" ? "\r" : undefined
      });
    }
  }
}

const SCENARIOS: Array<{
  name: string;
  type: (keyboard: SoftKeyboard) => Promise<void>;
  expected: string;
}> = [
  {
    name: "one composition per word",
    type: async k => {
      await k.compose("H");
      await k.compose("Hi");
      await k.commit("Hi");
      await k.commit(" ");
      await k.compose("y");
      await k.compose("yo");
      await k.finishComposing();
    },
    expected: "Hi yo"
  },
  {
    name: "a composed letter followed by plain commits",
    type: async k => {
      await k.compose("H");
      await k.finishComposing();
      await k.commit("i");
      await k.commit("!");
    },
    expected: "Hi!"
  },
  {
    name: "a composition per letter",
    type: async k => {
      for (const letter of ["H", "i", "!"]) {
        await k.compose(letter);
        await k.finishComposing();
      }
    },
    expected: "Hi!"
  },
  {
    name: "deleting text and joining lines",
    type: async k => {
      await k.commit("ab");
      await k.enter();
      await k.commit("c");
      await k.deleteBackward();
      await k.deleteBackward();
      await k.compose("d");
      await k.finishComposing();
    },
    expected: "abd"
  },
  {
    name: "deleting forward across a line end",
    type: async k => {
      await k.commit("ab");
      await k.enter();
      await k.commit("c");
      await k.moveLeft();
      await k.moveLeft();
      await k.deleteForward();
      await k.commit("d");
    },
    expected: "abdc"
  }
];

function documentOf(blip: Locator): Locator {
  return blip.locator("[kind='document']").first();
}

async function clickDone(page: Page): Promise<void> {
  await page
    .locator("[title='Done']:visible, [aria-label='Done']:visible")
    .first()
    .click();
  await expect(page.locator(".wave-editor-on")).toHaveCount(0);
}

test.describe("GWT editor with an Android soft keyboard", () => {
  test.setTimeout(120_000);

  for (const { name, type, expected } of SCENARIOS) {
    test(`a reply keeps everything typed: ${name}`, async ({ page }) => {
      await registerAndSignIn(page, BASE_URL, freshCredentials("android"));
      const gwt = new GwtPage(page, BASE_URL);
      await gwt.goto("/");
      // The search panel may be sliding out of the narrow screen, so don't aim at the button.
      await gwt.newWaveAffordance().evaluate(button => (button as HTMLElement).click());
      const editor = page.locator(".wave-editor-on");
      await expect(editor).toHaveCount(1);
      await editor.tap();
      await page.keyboard.type("hello", { delay: 20 });
      await expect(editor).toHaveText("hello");
      await clickDone(page);

      const blips = page.locator("[kind='b'][data-blip-id]");
      const rootId = await blips.first().getAttribute("data-blip-id");
      const root = page.locator(`[kind='b'][data-blip-id="${rootId}"]`);
      const reply = page.locator(`[kind='b'][data-blip-id]:not([data-blip-id="${rootId}"])`);
      await root.locator("[data-option='reply']").first().click({ force: true });
      // The keyboard only stays open if the reply gets the focus without another tap.
      await expect(editor).toHaveCount(1);
      await expect(editor).toBeFocused();

      await type(new SoftKeyboard(await page.context().newCDPSession(page)));
      await expect(editor).toHaveText(expected);
      await clickDone(page);

      // What was typed must have reached the document, not only the page.
      await expect(documentOf(reply)).toHaveText(expected);
      // Saving is asynchronous, so allow a few reloads.
      await expect(async () => {
        await page.reload();
        await expect(documentOf(root)).toHaveText("hello", { timeout: 5_000 });
        await expect(documentOf(reply)).toHaveText(expected, { timeout: 5_000 });
      }).toPass({ timeout: 30_000 });
    });
  }
});
