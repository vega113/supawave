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

/** Lets a test cut the page off from the server and restore the connection. */
async function controlConnection(page: Page): Promise<(online: boolean) => Promise<void>> {
  // The GWT client runs in an iframe that has a WebSocket of its own.
  await page.addInitScript(() => {
    const state = window as unknown as { sockets: WebSocket[]; offline: boolean };
    const Original = window.WebSocket;
    state.sockets = [];
    state.offline = false;
    window.WebSocket = class extends Original {
      constructor(url: string | URL, protocols?: string | string[]) {
        super(state.offline ? "ws://127.0.0.1:1/" : url, protocols);
        state.sockets.push(this);
      }
    };
  });
  return async online => {
    for (const frame of page.frames()) {
      await frame.evaluate(isOnline => {
        const state = window as unknown as { sockets?: WebSocket[]; offline: boolean };
        state.offline = !isOnline;
        if (!isOnline) {
          state.sockets?.forEach(socket => socket.close());
        }
      }, online);
    }
  };
}

/** Opens a new wave with one blip, and an empty reply to it that is ready for typing. */
async function openReply(page: Page): Promise<{ editor: Locator; root: Locator; reply: Locator }> {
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
  return { editor, root, reply };
}

/** Opens a new wave with a blip, a reply "first" to it, and a reply "second" to that. */
async function openNestedReplies(
  page: Page
): Promise<{ root: Locator; reply: Locator; nested: Locator }> {
  const { editor, root, reply } = await openReply(page);
  const keyboard = new SoftKeyboard(await page.context().newCDPSession(page));
  await keyboard.commit("first");
  // What is being replied to can still be read.
  await expect(documentOf(root)).toBeVisible();
  await clickDone(page);

  const byId = async (blip: Locator) =>
    page.locator(`[kind='b'][data-blip-id="${await blip.getAttribute("data-blip-id")}"]`);
  const first = await byId(reply);
  await first.locator("[data-option='reply']").first().click({ force: true });
  await expect(editor).toBeFocused();
  await keyboard.commit("second");
  await clickDone(page);
  await expect(page.locator("#unsavedStateContainer")).toHaveClass(/\bsaved\b/);
  // By id, because a thread that is shown alone is not inside its parent blip.
  const nested = await byId(first.locator("[kind='b'][data-blip-id]"));
  // Until a reload, new replies are rendered inside the text of their parent blip.
  await page.reload();
  await expect(documentOf(nested)).toHaveText("second");
  return { root, reply: first, nested };
}

test.describe("GWT editor with an Android soft keyboard", () => {
  test.setTimeout(120_000);

  for (const { name, type, expected } of SCENARIOS) {
    test(`a reply keeps everything typed: ${name}`, async ({ page }) => {
      const { editor, root, reply } = await openReply(page);

      await type(new SoftKeyboard(await page.context().newCDPSession(page)));
      await expect(editor).toHaveText(expected);
      await clickDone(page);

      // What was typed must have reached the document, not only the page.
      await expect(documentOf(reply)).toHaveText(expected);
      await expect(page.locator("#unsavedStateContainer")).toHaveClass(/\bsaved\b/);
      await page.reload();
      await expect(documentOf(root)).toHaveText("hello");
      await expect(documentOf(reply)).toHaveText(expected);
    });
  }

  test("a reply is saved after the connection was lost and restored", async ({ page }) => {
    const setOnline = await controlConnection(page);
    const { editor, root, reply } = await openReply(page);
    const keyboard = new SoftKeyboard(await page.context().newCDPSession(page));
    const status = page.locator("#netstatus");
    const saveState = page.locator("#unsavedStateContainer");

    await keyboard.commit("one");
    await expect(saveState).toHaveClass(/\bsaved\b/);
    await setOnline(false);
    await expect(status).not.toHaveClass(/\bonline\b/);
    await keyboard.commit(" two");
    await expect(saveState).toHaveClass(/\bsaving\b/);
    // Long enough for a failed attempt to reconnect.
    await page.waitForTimeout(4_000);

    await setOnline(true);
    await expect(status).toHaveClass(/\bonline\b/, { timeout: 30_000 });
    await expect(saveState).toHaveClass(/\bsaved\b/, { timeout: 15_000 });
    await keyboard.commit(" three");
    await expect(editor).toHaveText("one two three");
    await clickDone(page);
    await expect(saveState).toHaveClass(/\bsaved\b/);

    await page.reload();
    await expect(documentOf(root)).toHaveText("hello");
    await expect(documentOf(reply)).toHaveText("one two three");
  });

  test("opening the keyboard does not switch to another reply", async ({ page }) => {
    const { root, reply, nested } = await openNestedReplies(page);
    await reply.locator("[data-option='edit']").first().click({ force: true });
    await expect(page.locator(".wave-editor-on")).toHaveCount(1);

    // Chrome on Android makes the page shorter while the keyboard is open.
    await page.setViewportSize({ width: 360, height: 360 });
    const keyboard = new SoftKeyboard(await page.context().newCDPSession(page));
    await keyboard.commit("!");
    await expect(documentOf(reply)).toHaveText("first!");
    for (const blip of [root, reply, nested]) {
      await expect(documentOf(blip)).toBeVisible();
    }
    await page.setViewportSize({ width: 360, height: 740 });
    await clickDone(page);
    await expect(documentOf(reply)).toHaveText("first!");
    await expect(documentOf(root)).toHaveText("hello");
    await expect(documentOf(nested)).toHaveText("second");
  });

  test("a thread shown alone fits the screen and has a way back", async ({ page }) => {
    const { root, nested } = await openNestedReplies(page);
    const thread = page.locator("[kind='t'][data-depth='1']");
    const toggle = page.locator(`[id="${await thread.getAttribute("id")}"] [kind='g']`).first();
    await toggle.click({ force: true });
    await expect(documentOf(nested)).toBeHidden();
    await toggle.click({ force: true });

    await expect(page.locator(".slide-nav-active")).toHaveCount(1);
    await expect(documentOf(nested)).toBeVisible();
    await expect(documentOf(root)).toBeHidden();
    await expect
      .poll(() => nested.evaluate(blip => blip.getBoundingClientRect().left))
      .toBeGreaterThanOrEqual(0);

    await page.locator(".thread-nav-breadcrumb-segment").first().tap();
    await expect(page.locator(".slide-nav-active")).toHaveCount(0);
    await expect(documentOf(root)).toBeVisible();
    await expect(documentOf(nested)).toBeVisible();
  });
});
