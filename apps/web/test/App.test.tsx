import { act, cleanup, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { browser } from "../src/api/accountApi";
import { App } from "../src/App";
import { FakeEventSource, installFakeApi, REJECTED_KEY } from "./fakeApi";

vi.mock("@xterm/xterm", () => ({
  Terminal: class {
    cols = 80;
    rows = 24;
    loadAddon() {}
    open() {}
    focus() {}
    write() {}
    writeln() {}
    dispose() {}
    onData() {
      return { dispose() {} };
    }
  },
}));
vi.mock("@xterm/addon-fit", () => ({ FitAddon: class { fit() {} } }));

let api: ReturnType<typeof installFakeApi>;

beforeEach(() => {
  api = installFakeApi();
});

/**
 * Renders and waits until the workspaces have arrived from the (fake) API. From home it opens
 * the first workspace from its card, as most tests start inside it.
 */
async function renderLoaded() {
  render(<App />);
  if (globalThis.location.pathname === "/") {
    const card = await screen.findByRole("button", { name: "Starter" });
    await userEvent.setup().click(card);
  } else {
    await screen.findByRole("region", { name: "Workspace details" }).catch(() => undefined);
  }
  // The status stream opens in an effect after the list loads, so wait for it before
  // callers emit events; otherwise an emit can race the subscription.
  await waitFor(() => expect(() => FakeEventSource.latest()).not.toThrow());
}

const heading = () => screen.getByRole("heading", { level: 1 });
// The header naming the open workspace, with its status.
const sidebar = () => screen.getByRole("region", { name: "Workspace details" });
type User = ReturnType<typeof userEvent.setup>;

/** The step after the name: move on, wait for the VM types, and pick one if asked. */
async function chooseVmType(user: User, type?: string) {
  await user.click(screen.getByRole("button", { name: "Next" }));
  await screen.findAllByRole("radio");
  if (type) await user.click(screen.getAllByRole("radio").find((radio) => (radio as HTMLInputElement).value === type)!);
}

/** The last step: move on from the VM type, and paste a key for the preselected provider. */
async function enterKey(user: User, key = "sk-or-v1-test") {
  await user.click(screen.getByRole("button", { name: "Next" }));
  await user.click(await screen.findByRole("button", { name: "Paste a key instead" }));
  const field = screen.getByLabelText("OpenRouter API key");
  await user.click(screen.getByRole("checkbox", { name: /I acknowledge the third-party AI risks/ }));
  await user.type(field, key);
}

const path = () => globalThis.location.pathname;
const sessionsHere = () => screen.findByRole("heading", { name: "Start a session" });

/** Opens a page by URL before the app renders, as a pasted link or a reload would. */
function visit(url: string) {
  globalThis.history.replaceState(null, "", url);
}

/** Opens the selected workspace's settings and waits for its secrets. */
async function openSettings(user: User, section: "mcp" | "secrets" = "secrets") {
  await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
  await user.click(screen.getByRole("menuitem", { name: "Settings" }));
  if (section === "secrets") {
    await user.click(screen.getByRole("button", { name: "Secrets" }));
    await screen.findByLabelText("Secrets used");
  }
  return screen.getByRole("region", { name: section === "mcp" ? "MCP servers" : "Secrets" });
}

/** Opens the destructive confirmation without accepting it. */
async function requestWorkspaceDelete(user: User, name = "Starter") {
  await user.click(screen.getByRole("button", { name: `Actions for ${name}` }));
  await user.click(screen.getByRole("menuitem", { name: "Delete workspace" }));
  return screen.getByRole("dialog", { name: `Delete ${name}?` });
}

describe("App", () => {
  it("lists the workspaces at home, and opens one's sessions at its own address", async () => {
    render(<App />);
    const cards = await screen.findByRole("list", { name: "Workspaces" });
    expect(path()).toBe("/");
    expect(heading()).toHaveTextContent("Workspaces");
    expect(document.title).toBe("Workspaces — workspaced-ai");
    await userEvent.setup().click(within(cards).getByRole("button", { name: "Starter" }));
    await waitFor(() => expect(path()).toBe("/workspaces/starter"));
    expect(heading()).toHaveTextContent("Starter");
    await sessionsHere();
    expect(screen.getByRole("region", { name: "Sessions" })).toBeInTheDocument();
    // The page exists to start work, so the task box is ready to type into.
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveFocus();
    expect(document.title).toBe("Starter — workspaced-ai");
  });

  it("asks for a name, suggesting the next free one", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    const dialog = screen.getByRole("dialog", { name: "New workspace" });
    const field = within(dialog).getByRole("textbox", { name: "Name" });
    expect(field).toHaveValue("New Workspace");
    expect(field).toHaveFocus();
    // Enter moves on from the name and the default VM type, then creates once a key is typed.
    await user.keyboard("{Enter}");
    await screen.findByRole("radio", { name: /^Starter/ });
    await user.keyboard("{Enter}");
    await user.click(await screen.findByRole("button", { name: "Paste a key instead" }));
    await waitFor(() => expect(screen.getByLabelText("OpenRouter API key")).toHaveFocus());
    await user.keyboard("sk-or-v1-test");
    await user.click(screen.getByRole("checkbox", { name: /I acknowledge the third-party AI risks/ }));
    await user.click(screen.getByRole("button", { name: "Create workspace" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

    await user.click(screen.getByRole("button", { name: "New workspace" }));
    expect(screen.getByRole("textbox", { name: "Name" })).toHaveValue("New Workspace 2");
    await chooseVmType(user);
    await enterKey(user);
    await user.click(screen.getByRole("button", { name: "Create workspace" }));
    expect(await within(sidebar()).findByText("New Workspace 2")).toBeInTheDocument();
    expect(heading()).toHaveTextContent("New Workspace 2");
    expect(api.rows.map((w) => w.name)).toEqual(["Starter", "New Workspace", "New Workspace 2"]);
  });

  it("creates the workspace under the name typed, on the VM type chosen", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    // Typing replaces the selected suggestion, the way it does in a browser.
    await user.keyboard("Research");
    await chooseVmType(user, "cx33");
    await enterKey(user, " sk-or-v1-test ");
    await user.click(screen.getByRole("button", { name: "Create workspace" }));
    await waitFor(() => expect(heading()).toHaveTextContent("Research"));
    expect(path()).toBe("/workspaces/ws-1");
    await sessionsHere();
    expect(api.rows.at(-1)).toMatchObject({ name: "Research", modelProvider: "openrouter" });
    const [, init] = api.fetchFn.mock.calls.find(([url, i]) => String(url).endsWith("/api/v1/workspaces") && i?.method === "POST")!;
    expect(JSON.parse(String(init?.body))).toEqual({
      name: "Research",
      serverType: "cx33",
      modelProvider: "openrouter",
      connectorId: "connector-1",
      // The browser's zone, so the agent starts on the clock of whoever made it.
      timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone,
    });
  });

  it("creates a credential-free ChatGPT workspace and opens its Profile to connect", async () => {
    api.state.createStatus = "INITIALIZING";
    const user=userEvent.setup();await renderLoaded();
    await user.click(screen.getByRole("button",{name:"New workspace"}));
    await chooseVmType(user,"cx33");
    await user.click(screen.getByRole("button",{name:"Next"}));
    await user.click(screen.getByRole("radio",{name:/Use ChatGPT plan/}));
    expect(within(screen.getByRole("list",{name:"Steps"})).getAllByRole("listitem")).toHaveLength(5);
    expect(screen.getByRole("list",{name:"Steps"})).toHaveTextContent("Prepare workspace");
    expect(document.querySelector("input[type=password]")).not.toBeInTheDocument();
    expect(screen.queryByRole("button",{name:"Connect OpenRouter"})).not.toBeInTheDocument();
    await user.click(screen.getByRole("button",{name:"Create and connect ChatGPT"}));
    await waitFor(()=>expect(path()).toBe("/workspaces/ws-1/settings/profile"));
    await waitFor(()=>expect(screen.getByRole("radio",{name:/Use ChatGPT plan/})).toBeChecked());
    expect(screen.getByRole("button",{name:"Connect ChatGPT"})).toBeDisabled();
    expect(await screen.findByRole("status",{name:"Preparing workspace"})).toBeVisible();
    expect(screen.getByText("Step 4 of 5 · Workspace creation")).toBeVisible();
    const [,init]=api.fetchFn.mock.calls.find(([url,i])=>String(url).endsWith("/api/v1/workspaces")&&i?.method==="POST")!;
    expect(JSON.parse(String(init?.body))).toMatchObject({modelProvider:"openai",useChatGptPlan:true});
    expect(JSON.parse(String(init?.body))).not.toHaveProperty("apiKey");
    expect(JSON.parse(String(init?.body))).not.toHaveProperty("connectorId");
  });

  it("connects OpenRouter by default once the notice is acknowledged", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    await chooseVmType(user);
    await user.click(screen.getByRole("button", { name: "Next" }));

    expect(screen.getByRole("listitem", { current: "step" })).toHaveTextContent("Model provider");
    // The only provider is no choice, so no card asks for one.
    const connect = await screen.findByRole("button", { name: "Connect OpenRouter" });
    expect(screen.getByRole("group", { name: "Model provider" })).toBeVisible();
    expect(screen.getByRole("radio", { name: /Use ChatGPT plan/ })).toBeVisible();
    expect(screen.queryByLabelText("OpenRouter API key")).not.toBeInTheDocument();
    expect(connect).toBeDisabled();
    await user.click(screen.getByRole("checkbox", { name: /I acknowledge the third-party AI risks/ }));
    expect(connect).toBeEnabled();
  });

  it("keeps the dialog open on a key the provider refuses, and says so", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    await chooseVmType(user);
    await enterKey(user, REJECTED_KEY);
    await user.click(screen.getByRole("button", { name: "Create workspace" }));

    expect(await screen.findByText("OpenRouter did not accept this key")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create workspace" })).toBeDisabled();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(api.rows).toHaveLength(1);

    await user.type(screen.getByLabelText("OpenRouter API key"), "x");
    expect(screen.queryByText("OpenRouter did not accept this key")).not.toBeInTheDocument();
  });

  it("offers each VM type with its resources and price, the default chosen", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    expect(screen.getByRole("listitem", { current: "step" })).toHaveTextContent("Name");
    await chooseVmType(user);

    expect(screen.getByRole("listitem", { current: "step" })).toHaveTextContent("VM type");
    const types = screen.getByRole("group", { name: "VM type" });
    expect(within(types).getAllByRole("radio")).toHaveLength(3);
    expect(within(types).getByRole("radio", { name: /^Starter/ })).toBeChecked();
    expect(within(types).getByRole("radio", { name: /2 vCPU.*4 GB RAM.*40 GB disk/ })).toBeInTheDocument();
    expect(within(types).getByRole("radio", { name: /4 vCPU.*8 GB RAM.*80 GB disk/ })).not.toBeChecked();
    expect(types).toHaveTextContent("€0.35 a day €10.65 a month");
    expect(document.querySelector("input[type=password]")).not.toBeInTheDocument();
  });

  it("needs a name to move on, and keeps it when going back", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    const name = screen.getByRole("textbox", { name: "Name" });
    await user.clear(name);
    expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();

    await user.type(name, "Research");
    await chooseVmType(user, "cx33");
    await user.click(screen.getByRole("button", { name: "Back" }));
    expect(screen.getByRole("textbox", { name: "Name" })).toHaveValue("Research");
    await user.click(screen.getByRole("button", { name: "Next" }));
    expect(await screen.findByRole("radio", { name: /^Builder/ })).toBeChecked();
  });

  it("says so when the VM types cannot be loaded", async () => {
    api.state.fail = 500;
    const user = userEvent.setup();
    render(<App />);
    await screen.findByRole("alert");
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    await user.click(screen.getByRole("button", { name: "Next" }));
    const types = screen.getByRole("group", { name: "VM type" });
    expect(await within(types).findByText(/Could not load VM types/)).toBeInTheDocument();
    expect(within(types).queryByRole("radio")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Next" })).toBeDisabled();
  });

  it("closes the dialog on Cancel, Escape or the backdrop without creating anything", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    const open = () => user.click(screen.getByRole("button", { name: "New workspace" }));

    await open();
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    await open();
    await user.keyboard("{Escape}");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    await open();
    await user.click(screen.getByRole("button", { name: "Close" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

    expect(api.rows).toHaveLength(1);
  });

  it("shows a loader while creating, and cannot be closed until it finishes", async () => {
    let release = () => {};
    api.state.holdCreate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    await chooseVmType(user);
    await enterKey(user);
    await user.keyboard("{Enter}");

    const create = screen.getByRole("button", { name: "Create workspace" });
    expect(create).toHaveAttribute("aria-busy", "true");
    expect(create).toBeDisabled();
    expect(screen.getByRole("button", { name: "Back" })).toBeDisabled();
    expect(screen.getByRole("combobox", { name: "AI connector" })).toBeDisabled();
    await user.keyboard("{Escape}");
    expect(screen.getByRole("dialog")).toBeInTheDocument();

    release();
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  it("keeps the dialog and what was typed when creation fails", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    await chooseVmType(user, "cx33");
    await enterKey(user);
    api.state.fail = 503;
    await user.keyboard("{Enter}");
    expect(await screen.findByRole("alert")).toHaveTextContent("Could not save the AI connector");
    expect(screen.getByLabelText("OpenRouter API key")).toHaveValue("sk-or-v1-test");
    await user.click(screen.getByRole("button", { name: "Back" }));
    expect(screen.getByRole("radio", { name: /^Builder/ })).toBeChecked();
    await user.click(screen.getByRole("button", { name: "Back" }));
    expect(screen.getByRole("textbox", { name: "Name" })).toHaveValue("New Workspace");
  });

  it("renames from the item menu, and Escape cancels a rename", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Rename" }));
    const input = screen.getByRole("textbox", { name: "Workspace name" });
    expect(input).toHaveFocus();
    await user.clear(input);
    await user.type(input, "Research{Enter}");
    await waitFor(() => expect(heading()).toHaveTextContent("Research"));
    expect(api.rows).toEqual([
      { id: "starter", name: "Research", modelProvider: "openrouter", model: null, timeZone: "UTC", status: "READY", restartRequired: false },
    ]);

    await user.click(screen.getByRole("button", { name: "Actions for Research" }));
    await user.click(screen.getByRole("menuitem", { name: "Rename" }));
    await user.type(screen.getByRole("textbox", { name: "Workspace name" }), "x{Escape}");
    expect(heading()).toHaveTextContent("Research");
  });

  it("opens a Bash terminal for the selected workspace from its menu", async () => {
    class FakeSocket extends EventTarget {
      static readonly OPEN = 1;
      readonly url: string;
      readyState = 0;
      binaryType = "";
      constructor(url: string) {
        super();
        this.url = url;
      }
      send() {}
      close() {}
    }
    class FakeResizeObserver {
      observe() {}
      disconnect() {}
    }
    vi.stubGlobal("WebSocket", FakeSocket);
    vi.stubGlobal("ResizeObserver", FakeResizeObserver);
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Terminal" }));

    expect(path()).toBe("/workspaces/starter/terminal");
    expect(heading()).toHaveTextContent("Terminals");
    await user.click(await screen.findByRole("button", { name: "Create terminal" }));
    await screen.findByRole("heading", { name: "Terminal 1" });
    expect(screen.getByRole("region", { name: "Workspace terminal" })).toBeInTheDocument();
    expect(document.title).toBe("Terminal · Starter — workspaced-ai");
  });

  it("deletes down to the no-workspaces state", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    const dialog = await requestWorkspaceDelete(user);
    expect(dialog).toHaveTextContent("sessions, files, secrets, and workspace configuration");
    expect(api.rows).toHaveLength(1);
    await user.click(within(dialog).getByRole("button", { name: "Delete workspace" }));
    expect(await screen.findByText("No workspaces")).toBeInTheDocument();
    expect(api.rows).toEqual([]);
  });

  it("restarts the workspace's pod after confirming", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Restart" }));
    let dialog = screen.getByRole("dialog", { name: "Restart Starter?" });
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toHaveFocus();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(api.restarted).toEqual([]);

    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Restart" }));
    dialog = screen.getByRole("dialog", { name: "Restart Starter?" });
    expect(dialog).toHaveTextContent("Sessions, files, and secrets are kept");
    await user.click(within(dialog).getByRole("button", { name: "Restart workspace" }));
    expect(dialog).not.toBeInTheDocument();
    await waitFor(() => expect(api.restarted).toEqual(["starter"]));
    expect(api.rows).toHaveLength(1);
  });

  it("shows the workspace starting from the restart click, before the API answers", async () => {
    let release = () => {};
    api.state.holdRestart = new Promise<void>((resolve) => {
      release = resolve;
    });
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Restart" }));
    await user.click(screen.getByRole("button", { name: "Restart workspace" }));

    expect(within(sidebar()).getByRole("status", { name: "Initializing" })).toBeInTheDocument();
    expect(screen.getByText("Restarting your workspace")).toBeInTheDocument();
    release();
    await waitFor(() => expect(api.restarted).toEqual(["starter"]));
    FakeEventSource.emit("starter", "READY");
    await waitFor(() =>
      expect(within(sidebar()).queryByRole("status", { name: "Initializing" })).not.toBeInTheDocument(),
    );
  });

  it("offers no restart, terminal or monitoring while the workspace is starting", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    FakeEventSource.emit("starter", "INITIALIZING");
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    expect(screen.getByRole("menuitem", { name: "Restart" })).toBeDisabled();
    expect(screen.getByRole("menuitem", { name: "Terminal" })).toBeDisabled();
    expect(screen.getByRole("menuitem", { name: "Monitoring" })).toBeDisabled();
    expect(screen.getByRole("menuitem", { name: "Delete workspace" })).toBeEnabled();
  });

  it("puts the status back when a restart is refused", async () => {
    api.state.failRestart = true;
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Restart" }));
    await user.click(screen.getByRole("button", { name: "Restart workspace" }));

    expect(await screen.findByText("Could not restart the workspace")).toBeInTheDocument();
    expect(within(sidebar()).queryByRole("status", { name: "Initializing" })).not.toBeInTheDocument();
  });

  it("cancels workspace deletion from Cancel, Escape, or the backdrop", async () => {
    const user = userEvent.setup();
    await renderLoaded();

    let dialog = await requestWorkspaceDelete(user);
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toHaveFocus();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

    await requestWorkspaceDelete(user);
    await user.keyboard("{Escape}");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

    dialog = await requestWorkspaceDelete(user);
    await user.click(screen.getByRole("button", { name: "Close" }));
    expect(dialog).not.toBeInTheDocument();
    expect(api.rows).toHaveLength(1);
  });

  it("shows the workspace deleting until its pod is gone", async () => {
    let release = () => {};
    api.state.holdDelete = new Promise<void>((resolve) => {
      release = resolve;
    });
    const user = userEvent.setup();
    await renderLoaded();
    const dialog = await requestWorkspaceDelete(user);
    await user.click(within(dialog).getByRole("button", { name: "Delete workspace" }));

    expect(within(sidebar()).getByRole("status", { name: "Deleting" })).toBeInTheDocument();
    expect(screen.getByText("Deleting workspace")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Actions for Starter" })).toBeDisabled();
    // The pod disappearing mid-delete is expected, not a failure to show.
    FakeEventSource.emit("starter", "FAILED");
    expect(screen.getByText("Deleting workspace")).toBeInTheDocument();

    release();
    expect(await screen.findByText("No workspaces")).toBeInTheDocument();
  });

  it("puts the workspace back when its delete fails", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    api.state.fail = 500;
    const dialog = await requestWorkspaceDelete(user);
    await user.click(within(dialog).getByRole("button", { name: "Delete workspace" }));
    expect(await screen.findByText("Could not delete the workspace")).toBeInTheDocument();
    expect(screen.getByRole("region", { name: "Sessions" })).toBeInTheDocument();
    expect(within(sidebar()).queryByRole("status")).not.toBeInTheDocument();
  });

  it("drops a workspace another tab deleted", async () => {
    await renderLoaded();
    FakeEventSource.emitDeleted("starter");
    expect(screen.getByText("No workspaces")).toBeInTheDocument();
  });

  it("closes an item menu on an outside click", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    expect(screen.getByRole("menu")).toBeInTheDocument();
    await user.click(heading());
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();
  });

  it("shows the version, API Reference link and the theme switch in the admin account menu", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Account menu" }));
    const menu = screen.getByRole("menu");
    expect(within(menu).getByText("dev")).toBeInTheDocument();
    expect(within(menu).queryByText("API")).not.toBeInTheDocument();
    expect(within(menu).getByRole("menuitem", { name: "API Reference" })).toHaveAttribute(
      "href",
      "/api/v1/swagger-ui",
    );

    await user.click(within(menu).getByRole("button", { name: "Light" }));
    expect(within(menu).getByRole("button", { name: "Light" })).toHaveAttribute(
      "aria-pressed",
      "true",
    );

    await user.click(within(menu).getByRole("menuitem", { name: "Settings" }));
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();
  });

  it("hides the version and API Reference from the regular user account menu", async () => {
    api.auth.account = { ...api.auth.account, role: "USER" };
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Account menu" }));
    const menu = screen.getByRole("menu");
    expect(within(menu).queryByText("Version")).not.toBeInTheDocument();
    expect(within(menu).queryByText("dev")).not.toBeInTheDocument();
    expect(within(menu).queryByRole("menuitem", { name: "API Reference" })).not.toBeInTheDocument();
    expect(within(menu).getByRole("menuitem", { name: "Settings" })).toBeInTheDocument();
    expect(within(menu).getByRole("menuitem", { name: /Billing/ })).toBeInTheDocument();
  });

  it("closes the account menu on Escape and from Logout", async () => {
    vi.spyOn(browser, "open").mockImplementation(() => {});
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "Account menu" }));
    await user.keyboard("{Escape}");
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Account menu" }));
    await user.click(screen.getByRole("menuitem", { name: "Logout" }));
    expect(screen.queryByRole("menu")).not.toBeInTheDocument();
  });

  it("shows a loading state, then an error the user can dismiss", async () => {
    api.state.fail = 500;
    // Held until the loading state has been seen; the account check runs before it.
    let release!: () => void;
    const held = new Promise<void>((resolve) => (release = resolve));
    const answer = api.fetchFn.getMockImplementation()!;
    api.fetchFn.mockImplementation(async (input, init) => {
      if (String(input).endsWith("/api/v1/workspaces")) await held;
      return answer(input, init);
    });
    render(<App />);
    expect(await screen.findByText("Loading workspaces…")).toBeInTheDocument();
    expect(within(screen.getByRole("main")).getByRole("list", { hidden: true, name: "" })).toHaveAttribute("aria-busy", "true");
    release();
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Could not load workspaces");
    await userEvent.setup().click(within(alert).getByRole("button", { name: "Dismiss" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("shows a new workspace initializing until its environment is ready", async () => {
    api.state.createStatus = "INITIALIZING";
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(screen.getByRole("button", { name: "New workspace" }));
    await chooseVmType(user);
    await enterKey(user);
    await user.keyboard("{Enter}");

    expect(await screen.findByText("Starting the workspace")).toBeInTheDocument();
    expect(within(sidebar()).getByRole("status", { name: "Initializing" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "New session" })).not.toBeInTheDocument();
    expect(screen.queryByRole("textbox", { name: "Message" })).not.toBeInTheDocument();

    // The page opens on its own once the workspace is ready.
    FakeEventSource.emit("ws-1", "READY");
    await sessionsHere();
    expect(within(sidebar()).queryByRole("status")).not.toBeInTheDocument();
  });

  it("shows a workspace whose environment failed", async () => {
    await renderLoaded();
    FakeEventSource.emit("starter", "FAILED");
    expect(screen.getByText("Workspace unavailable")).toBeInTheDocument();
    expect(within(sidebar()).getByRole("status", { name: "Failed" })).toBeInTheDocument();
  });


  it("shows the owner profile on its own settings route and keeps Secrets separate", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);
    expect(screen.getByRole("navigation", { name: "Workspace settings sections" })).toBeVisible();
    expect(screen.queryByRole("navigation", { name: "Breadcrumb" })).not.toBeInTheDocument();
    expect(path()).toBe("/workspaces/starter/settings/secrets");
    expect(document.title).toBe("Settings · Starter — workspaced-ai");
    expect(screen.queryByRole("combobox", { name: "Saved connector" })).not.toBeInTheDocument();
    expect(within(secrets).queryByRole("button", { name: /Remove/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Profile" }));
    expect(path()).toBe("/workspaces/starter/settings/profile");
    expect(await screen.findByRole("combobox", { name: "Saved connector" })).toBeVisible();
    expect(screen.getByRole("region", { name: "Profile" })).toBeVisible();
    expect(screen.getByRole("link", { name: "Manage AI connectors in General settings" })).toHaveAttribute("href", "/settings/ai-connectors");
    expect(within(secrets).queryByRole("button", { name: /Remove/ })).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Sessions" }));
    await screen.findByRole("button", { name: "Enabled" });
    expect(screen.getByRole("region", { name: "Session TTL" })).toBeVisible();
    await user.click(screen.getByRole("button", { name: "Enabled" }));
    await user.selectOptions(screen.getByRole("combobox", { name: "Delete after inactivity of" }), "24");
    await user.click(screen.getByRole("button", { name: "Secrets" }));
    await user.click(screen.getByRole("button", { name: "Sessions" }));
    expect(screen.getByRole("combobox", { name: "Delete after inactivity of" })).toHaveValue("24");
    await user.click(screen.getByRole("button", { name: "Save session settings" }));
    expect(api.sessionTtl.get("starter")).toEqual({ sessionTtlEnabled: true, sessionTtlHours: 24 });

    await user.click(screen.getByRole("link", { name: "Sessions" }));
    expect(path()).toBe("/workspaces/starter");
    await sessionsHere();
  });

  it("adds a secret by name and value, and never shows the value again", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);
    const add = within(secrets).getByRole("button", { name: "Add" });
    expect(add).toBeDisabled();
    await user.type(within(secrets).getByRole("textbox", { name: "Name" }), "GITHUB_TOKEN");
    await user.type(within(secrets).getByLabelText("Value"), "ghp_secret");
    await user.click(add);

    expect(await within(secrets).findByText("GITHUB_TOKEN")).toBeInTheDocument();
    expect(within(secrets).getByRole("textbox", { name: "Name" })).toHaveValue("");
    expect(within(secrets).getByLabelText("Value")).toHaveValue("");
    expect(screen.queryByText("ghp_secret")).not.toBeInTheDocument();
    expect(api.sent).toEqual([{ name: "GITHUB_TOKEN", value: "ghp_secret" }]);
  });

  it("counts the secrets added against the limit, the provider key not counted", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);
    expect(within(secrets).getByLabelText("Secrets used")).toHaveTextContent("0 of 50 secrets used");

    await user.type(within(secrets).getByRole("textbox", { name: "Name" }), "GITHUB_TOKEN");
    await user.type(within(secrets).getByLabelText("Value"), "ghp_secret");
    await user.click(within(secrets).getByRole("button", { name: "Add" }));
    await within(secrets).findByText("GITHUB_TOKEN");
    expect(within(secrets).getByLabelText("Secrets used")).toHaveTextContent("1 of 50 secrets used");
  });

  it("stops adding once the workspace holds fifty", async () => {
    api.secrets.set("starter", Array.from({ length: 50 }, (_, i) => `S${i}`));
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);

    expect(within(secrets).getByLabelText("Secrets used")).toHaveTextContent(
      "50 of 50 secrets used. Remove one to add another.",
    );
    expect(within(secrets).getByRole("textbox", { name: "Name" })).toBeDisabled();
    expect(within(secrets).getByRole("button", { name: "Add" })).toBeDisabled();
  });

  it("warns that changed secrets need a restart, and restarts from the warning", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);
    expect(screen.queryByRole("status", { name: "Restart required" })).not.toBeInTheDocument();
    await user.type(within(secrets).getByRole("textbox", { name: "Name" }), "GITHUB_TOKEN");
    await user.type(within(secrets).getByLabelText("Value"), "ghp_secret");
    await user.click(within(secrets).getByRole("button", { name: "Add" }));

    const warning = await screen.findByRole("status", { name: "Restart required" });
    expect(warning).toHaveTextContent("only after it restarts");
    await user.click(within(warning).getByRole("button", { name: "Restart workspace" }));
    const dialog = screen.getByRole("dialog", { name: "Restart Starter?" });
    await user.click(within(dialog).getByRole("button", { name: "Restart workspace" }));

    await waitFor(() => expect(api.restarted).toEqual(["starter"]));
    await waitFor(() =>
      expect(screen.queryByRole("status", { name: "Restart required" })).not.toBeInTheDocument(),
    );
  });

  it("keeps the restart warning across reloads until the workspace restarts", async () => {
    api.rows[0] = { ...api.rows[0], restartRequired: true };
    const user = userEvent.setup();
    await renderLoaded();
    await openSettings(user);
    expect(screen.getByRole("status", { name: "Restart required" })).toBeInTheDocument();
  });

  it("refuses a name that is not an environment variable, or one already set", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);
    const name = within(secrets).getByRole("textbox", { name: "Name" });
    await user.type(name, "1-TOKEN");
    await user.type(within(secrets).getByLabelText("Value"), "x");
    await user.click(within(secrets).getByRole("button", { name: "Add" }));
    expect(name).toHaveAccessibleDescription(
      "Use letters, digits and underscores, not starting with a digit",
    );
    expect(api.sent).toEqual([]);

    await user.clear(name);
    await user.type(name, "OPENROUTER_API_KEY");
    await user.click(within(secrets).getByRole("button", { name: "Add" }));
    await waitFor(() =>
      expect(name).toHaveAccessibleDescription("OPENROUTER_API_KEY is already set for this workspace"),
    );
    expect(name).toHaveValue("OPENROUTER_API_KEY");

    api.state.fail = 500;
    await user.click(within(secrets).getByRole("button", { name: "Add" }));
    await waitFor(() => expect(name).toHaveAccessibleDescription("Could not add the secret"));
  });

  it("removes a secret, showing it removing until the API answers", async () => {
    api.secrets.set("starter", ["GITHUB_TOKEN"]);
    let release = () => {};
    api.state.holdSecretRemove = new Promise<void>((resolve) => {
      release = resolve;
    });
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);
    await user.click(within(secrets).getByRole("button", { name: "Remove GITHUB_TOKEN" }));
    expect(within(secrets).getByRole("status", { name: "Removing GITHUB_TOKEN" })).toBeInTheDocument();
    release();
    await waitFor(() => expect(within(secrets).queryByText("GITHUB_TOKEN")).not.toBeInTheDocument());
    expect(api.secrets.get("starter")).toEqual([]);
  });

  it("reports secrets that cannot be loaded or removed", async () => {
    api.secrets.set("starter", ["GITHUB_TOKEN"]);
    const user = userEvent.setup();
    await renderLoaded();
    const secrets = await openSettings(user);
    api.state.fail = 500;
    await user.click(within(secrets).getByRole("button", { name: "Remove GITHUB_TOKEN" }));
    expect(await within(secrets).findByRole("alert")).toHaveTextContent("Could not remove GITHUB_TOKEN");
    expect(within(secrets).getByText("GITHUB_TOKEN")).toBeInTheDocument();
    await user.click(within(secrets).getByRole("button", { name: "Dismiss" }));
    expect(within(secrets).queryByRole("alert")).not.toBeInTheDocument();
  });

  it("reports secrets that cannot be loaded", async () => {
    visit("/workspaces/starter/settings");
    render(<App />);
    await screen.findByRole("navigation", { name: "Workspace settings sections" });
    api.state.fail = 500;
    // Loaded before the failure, so reopen the page to load again.
    act(() => {
      globalThis.history.pushState(null, "", "/workspaces/starter");
      globalThis.dispatchEvent(new PopStateEvent("popstate"));
    });
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Settings" }));
    expect(await screen.findByText("Could not load the secrets")).toBeInTheDocument();
  });

  it("leaves settings when another workspace is selected", async () => {
    api.rows.push({ id: "other", name: "Other", modelProvider: "openrouter", model: null, timeZone: "UTC", status: "READY", restartRequired: false });
    const user = userEvent.setup();
    await renderLoaded();
    await openSettings(user);
    await user.click(screen.getByRole("link", { name: "Sessions" }));
    await user.click(screen.getByRole("button", { name: "Switch workspace" }));
    await user.click(screen.getByRole("menuitem", { name: "Other" }));
    expect(heading()).toHaveTextContent("Other");
    expect(path()).toBe("/workspaces/other");
    await sessionsHere();
  });

  it("shows a paused workspace as such, with its tools off and a way to add funds", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    FakeEventSource.emit("starter", "PAUSED");

    expect(screen.getByText("Workspace paused")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Terminal" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Add funds" }));
    expect(path()).toBe("/billing");
  });

  it("opens settings for a workspace that is not ready", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    FakeEventSource.emit("starter", "FAILED");
    expect(screen.getByText("Workspace unavailable")).toBeInTheDocument();
    await openSettings(user);
    expect(screen.getByRole("navigation", { name: "Workspace settings sections" })).toBeVisible();
  });

  it("starts a session from a typed task and streams the reply into its own page", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await sessionsHere();
    await user.type(screen.getByRole("textbox", { name: "Message" }), "List the files{Enter}");

    await waitFor(() => expect(path()).toBe("/workspaces/starter/sessions/s-1"));
    // Sent by the session page once it is listening, so the reply streams from its first token.
    await waitFor(() => expect(api.prompts).toEqual([{ sessionId: "s-1", text: "List the files" }]));
    expect(FakeEventSource.latest("/sessions/s-1/events")).toBeDefined();
    expect(heading()).toHaveTextContent("New session");
    expect(screen.getByText("Working…")).toBeInTheDocument();
    // Shown at once, before the server echoes it back.
    expect(screen.getByRole("listitem", { name: "You" })).toHaveTextContent("List the files");
    expect(screen.queryByRole("status", { name: "Loading the conversation" })).not.toBeInTheDocument();

    FakeEventSource.emitSession("status", { busy: true });
    FakeEventSource.emitSession("message", { id: "m1", role: "user" });
    FakeEventSource.emitSession("part", {
      messageId: "m1",
      part: { id: "p1", type: "text", text: "List the files", tool: null, status: null },
    });
    FakeEventSource.emitSession("message", { id: "m2", role: "assistant" });
    FakeEventSource.emitSession("part", {
      messageId: "m2",
      part: { id: "t1", type: "tool", text: "List files", tool: "bash", status: "running" },
    });
    FakeEventSource.emitSession("delta", { messageId: "m2", partId: "p2", delta: "There are " });
    FakeEventSource.emitSession("delta", { messageId: "m2", partId: "p2", delta: "**none**." });

    expect(screen.getByRole("listitem", { name: "You" })).toHaveTextContent("List the files");
    expect(screen.getAllByRole("listitem", { name: "You" })).toHaveLength(1);
    const agent = screen.getByRole("listitem", { name: "Agent" });
    expect(agent).toHaveTextContent("There are none.");
    expect(within(agent).getByText("none").tagName).toBe("STRONG");
    expect(within(agent).getByText("bash")).toBeInTheDocument();
    expect(within(agent).getByRole("status", { name: "Running" })).toBeInTheDocument();

    // While the agent works, the send button stops it instead.
    await user.click(screen.getByRole("button", { name: "Stop" }));
    await waitFor(() => expect(api.aborted).toEqual(["s-1"]));

    // The model the workspace is connected to names the session after the first exchange.
    FakeEventSource.emitSession("title", { title: "Listing files" });
    expect(heading()).toHaveTextContent("Listing files");
    expect(document.title).toBe("Listing files · Starter — workspaced-ai");

    api.messages.set("s-1", [
      { id: "m1", role: "user", parts: [{ id: "p1", type: "text", text: "List the files", tool: null, status: null }] },
      {
        id: "m2",
        role: "assistant",
        parts: [
          { id: "t1", type: "tool", text: "List files", tool: "bash", status: "completed" },
          { id: "p2", type: "text", text: "There are **none**.", tool: null, status: null },
        ],
      },
    ]);
    FakeEventSource.emitSession("status", { busy: false });
    // Idle reconciles with the history, which holds the finished tool call.
    expect(await within(agent).findByRole("img", { name: "Done" })).toBeInTheDocument();
    expect(screen.queryByText("Working…")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Send" })).toBeInTheDocument();
  });

  it("lists sessions newest first and opens one with its history", async () => {
    const twoDaysAgo = new Date(Date.now() - 2 * 24 * 3600 * 1000).toISOString();
    api.sessions.set("starter", [
      { id: "old", title: "Old chat", path: "/home/workspace/sessions/old", createdAt: twoDaysAgo },
      { id: "new", title: null, path: "/home/workspace/sessions/new", createdAt: new Date().toISOString() },
    ]);
    api.messages.set("old", [
      {
        id: "m1",
        role: "assistant",
        parts: [
          { id: "r", type: "reasoning", text: "Thinking it over", tool: null, status: null },
          { id: "x", type: "tool", text: null, tool: "edit", status: "error" },
          { id: "e", type: "text", text: "", tool: null, status: null },
          { id: "t", type: "text", text: "Earlier answer <b>raw</b>\n\n- one\n- two", tool: null, status: null },
        ],
      },
    ]);
    const user = userEvent.setup();
    await renderLoaded();
    const list = await screen.findByRole("region", { name: "Sessions" });
    await within(list).findByText("Old chat");
    expect(within(list).getAllByRole("listitem").map((card) => card.textContent)).toEqual([
      "New sessionjust now",
      "Old chat2 days ago",
    ]);
    expect(within(list).getByText("2 days ago")).toBeInTheDocument();

    await user.click(within(list).getByText("Old chat"));
    expect(path()).toBe("/workspaces/starter/sessions/old");
    expect(heading()).toHaveTextContent("Old chat");
    const agent = await screen.findByRole("listitem", { name: "Agent" });
    expect(agent).toHaveTextContent("Earlier answer");
    // Model output is markdown, never markup: raw HTML is shown, not rendered.
    expect(agent.querySelector("b")).toBeNull();
    expect(agent).toHaveTextContent("<b>raw</b>");
    expect(within(agent).getAllByRole("listitem").map((li) => li.textContent)).toEqual(["one", "two"]);
    expect(within(agent).getByText("Thinking")).toBeInTheDocument();
    expect(within(agent).getByRole("img", { name: "Failed" })).toBeInTheDocument();

    await user.type(screen.getByRole("textbox", { name: "Message" }), "More{Enter}");
    await waitFor(() => expect(api.prompts).toEqual([{ sessionId: "old", text: "More" }]));

    // Back returns to the list, as the browser's own button does.
    act(() => {
      globalThis.history.back();
    });
    await waitFor(() => expect(path()).toBe("/workspaces/starter"));
    await sessionsHere();
  });

  it("lists scheduled task runs on a tab of their own", async () => {
    const now = new Date().toISOString();
    api.sessions.set("starter", [
      { id: "mine", title: "My chat", path: "/home/workspace/sessions/mine", createdAt: now, task: null },
      { id: "run", title: "pr-summary", path: "/home/workspace/sessions/run", createdAt: now, task: "pr-summary" },
    ]);
    const user = userEvent.setup();
    await renderLoaded();
    const list = await screen.findByRole("region", { name: "Sessions" });
    await within(list).findByText("My chat");
    expect(within(list).queryByText("pr-summary")).not.toBeInTheDocument();

    await user.selectOptions(within(list).getByRole("combobox", { name: "Sessions shown" }), "scheduled");
    expect(within(list).getByRole("heading", { name: "Scheduled runs" })).toBeInTheDocument();
    expect(within(list).getAllByRole("listitem").map((card) => card.textContent)).toEqual(["pr-summaryjust now"]);

    await user.click(within(list).getByText("pr-summary"));
    expect(path()).toBe("/workspaces/starter/sessions/run");
  });

  it("creates sessions only from the task input, and deletes one from its page", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await sessionsHere();
    expect(screen.queryByRole("button", { name: "New session" })).not.toBeInTheDocument();
    await user.type(screen.getByRole("textbox", { name: "Message" }), "Draft a plan{Enter}");
    await waitFor(() => expect(path()).toBe("/workspaces/starter/sessions/s-1"));

    await user.click(screen.getByRole("button", { name: "Delete session: New session" }));
    const dialog = screen.getByRole("dialog", { name: "Delete session?" });
    expect(dialog).toHaveTextContent("Your workspace and its files will be kept");
    expect(path()).toBe("/workspaces/starter/sessions/s-1");
    expect(api.sessions.get("starter")).toHaveLength(1);
    expect(screen.queryByRole("button", { name: "Actions for Starter" })).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Delete session" }));
    await waitFor(() => expect(path()).toBe("/workspaces/starter"));
    await waitFor(() => expect(api.sessions.get("starter")).toEqual([]));
    await sessionsHere();
  });

  it("paginates session history after ten items", async () => {
    api.sessions.set(
      "starter",
      Array.from({ length: 12 }, (_, index) => ({
        id: `s-${index + 1}`,
        title: `Session ${index + 1}`,
        path: `/p/s-${index + 1}`,
        createdAt: new Date(Date.now() - index * 1000).toISOString(),
      })),
    );
    const user = userEvent.setup();
    await renderLoaded();
    const list = await screen.findByRole("region", { name: "Sessions" });
    await within(list).findByText("Session 12");

    expect(within(list).getAllByRole("listitem")).toHaveLength(10);
    expect(within(list).queryByText("Session 2")).not.toBeInTheDocument();
    expect(within(list).getByText("Page 1 of 2")).toBeInTheDocument();

    await user.click(within(list).getByRole("button", { name: "Next session page" }));
    expect(within(list).getAllByRole("listitem")).toHaveLength(2);
    expect(within(list).getByText("Session 2")).toBeInTheDocument();
    expect(within(list).getByText("Session 1")).toBeInTheDocument();
    expect(within(list).getByText("Page 2 of 2")).toBeInTheDocument();
  });

  it("deletes a session from the list", async () => {
    api.sessions.set("starter", [
      { id: "a", title: "Keep", path: "/p/a", createdAt: new Date().toISOString() },
    ]);
    const user = userEvent.setup();
    await renderLoaded();
    const list = await screen.findByRole("region", { name: "Sessions" });
    await user.click(await within(list).findByRole("button", { name: "Delete Keep" }));
    const dialog = screen.getByRole("dialog", { name: "Delete session?" });
    expect(dialog).toHaveTextContent("Keep");
    expect(api.sessions.get("starter")).toHaveLength(1);
    await user.click(within(dialog).getByRole("button", { name: "Delete session" }));
    await waitFor(() => expect(within(list).queryByText("Keep")).not.toBeInTheDocument());
    expect(within(list).getByText(/No sessions yet/)).toBeInTheDocument();
  });

  it("deletes chosen sessions at once, keeping the choice when the dialog is cancelled", async () => {
    const at = new Date().toISOString();
    api.sessions.set("starter", ["a", "b", "c"].map((id) => ({ id, title: `Session ${id}`, path: `/p/${id}`, createdAt: at })));
    const user = userEvent.setup();
    await renderLoaded();
    const list = await screen.findByRole("region", { name: "Sessions" });
    await user.click(await within(list).findByRole("button", { name: "Select" }));
    // Selecting does not open a session.
    await user.click(within(list).getByRole("checkbox", { name: /Session a/ }));
    await user.click(within(list).getByRole("checkbox", { name: /Session c/ }));
    expect(path()).toBe("/workspaces/starter");
    const toolbar = within(list).getByRole("toolbar", { name: "Selected sessions" });
    expect(toolbar).toHaveTextContent("2 selected");

    await user.click(within(toolbar).getByRole("button", { name: "Delete 2" }));
    await user.click(within(screen.getByRole("dialog", { name: "Delete 2 sessions?" })).getByRole("button", { name: "Cancel" }));
    expect(api.sessions.get("starter")).toHaveLength(3);
    expect(toolbar).toHaveTextContent("2 selected");

    await user.click(within(toolbar).getByRole("button", { name: "Delete 2" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Delete 2 sessions" }));
    await waitFor(() => expect(within(list).queryByText("Session a")).not.toBeInTheDocument());
    expect(within(list).queryByText("Session c")).not.toBeInTheDocument();
    expect(within(list).getByText("Session b")).toBeInTheDocument();
    expect(within(list).queryByRole("toolbar")).not.toBeInTheDocument();

    await user.click(within(list).getByRole("button", { name: "Select" }));
    await user.click(within(list).getByLabelText("Select all 1"));
    await user.click(within(list).getByRole("button", { name: "Delete 1" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Delete 1 session" }));
    expect(await within(list).findByText(/No sessions yet/)).toBeInTheDocument();
  });

  it("isolates general settings navigation from workspace management", async () => {
    visit("/settings");
    render(<App />);
    await screen.findByRole("heading", { name: "General settings" });
    expect(screen.getByRole("navigation", { name: "Settings sections" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Actions for Starter" })).not.toBeInTheDocument();
    const user = userEvent.setup();
    await user.click(screen.getByRole("link", { name: "Workspaces" }));
    await screen.findByRole("list", { name: "Workspaces" });
    expect(path()).toBe("/");
    expect(screen.getByRole("button", { name: "Actions for Starter" })).toBeInTheDocument();
  });

  it("keeps a session open when deletion is cancelled or fails", async () => {
    api.sessions.set("starter", [{ id: "keep", title: "Important conversation", path: "/p/keep", createdAt: new Date().toISOString() }]);
    visit("/workspaces/starter/sessions/keep");
    const user = userEvent.setup();
    await renderLoaded();
    await screen.findByRole("heading", { name: "Important conversation" });
    expect(screen.getByRole("navigation", { name: "Session navigation" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Actions for Starter" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Delete session: Important conversation" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Cancel" }));
    expect(api.sessions.get("starter")).toHaveLength(1);
    expect(path()).toBe("/workspaces/starter/sessions/keep");
    api.state.harnessDown = true;
    await user.click(screen.getByRole("button", { name: "Delete session: Important conversation" }));
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Delete session" }));
    await screen.findByText("Could not delete the session");
    expect(path()).toBe("/workspaces/starter/sessions/keep");
    expect(api.sessions.get("starter")).toHaveLength(1);
  });

  it("deletes another session from its sidebar row and starts a new task from the bottom action", async () => {
    api.sessions.set("starter", [
      { id: "active", title: "Current conversation", path: "/p/active", createdAt: new Date().toISOString() },
      { id: "other", title: "Old conversation", path: "/p/other", createdAt: new Date().toISOString() },
    ]);
    visit("/workspaces/starter/sessions/active");
    const user = userEvent.setup();
    await renderLoaded();
    await screen.findByRole("heading", { name: "Current conversation" });
    await user.click(screen.getByRole("button", { name: "Delete session: Old conversation" }));
    const dialog = screen.getByRole("dialog", { name: "Delete session?" });
    expect(dialog).toHaveTextContent("Old conversation");
    await user.click(within(dialog).getByRole("button", { name: "Delete session" }));
    await waitFor(() => expect(api.sessions.get("starter")?.map((session) => session.id)).toEqual(["active"]));
    expect(path()).toBe("/workspaces/starter/sessions/active");
    expect(heading()).toHaveTextContent("Current conversation");
    await user.click(screen.getByRole("button", { name: "New session" }));
    await sessionsHere();
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveFocus();
  });

  it("reports a harness that is not answering, and keeps what was typed", async () => {
    api.state.harnessDown = true;
    const user = userEvent.setup();
    await renderLoaded();
    expect(await screen.findByText("Could not load the sessions")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Dismiss" }));

    const message = screen.getByRole("textbox", { name: "Message" });
    await user.type(message, "Hello{Enter}");
    expect(await screen.findByText("Could not start a session. Is the workspace ready?")).toBeInTheDocument();
    expect(message).toHaveValue("Hello");
    expect(path()).toBe("/workspaces/starter");
  });

  it("opens a session from a link, and reports what goes wrong in it", async () => {
    api.sessions.set("starter", [{ id: "a", title: "Chat", path: "/p/a", createdAt: new Date().toISOString() }]);
    visit("/workspaces/starter/sessions/a");
    const user = userEvent.setup();
    await renderLoaded();
    expect(await screen.findByRole("heading", { level: 1, name: "Chat" })).toBeInTheDocument();
    await waitFor(() => expect(() => FakeEventSource.latest("/sessions/a/events")).not.toThrow());
    FakeEventSource.emitSession("error", { message: "User not found." });
    expect(screen.getByText("User not found.")).toBeInTheDocument();

    api.state.harnessDown = true;
    await user.type(screen.getByRole("textbox", { name: "Message" }), "Hi{Enter}");
    expect(await screen.findByText("Could not send the message")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Send" })).toBeInTheDocument();
  });

  it("sends a stale session link back to its workspace, and an unknown workspace home", async () => {
    visit("/workspaces/starter/sessions/gone");
    await renderLoaded();
    await waitFor(() => expect(path()).toBe("/workspaces/starter"));
    cleanup();

    visit("/workspaces/nowhere");
    render(<App />);
    await waitFor(() => expect(path()).toBe("/"));
    expect(await screen.findByRole("list", { name: "Workspaces" })).toBeInTheDocument();
  });

  it("does not ask a workspace that is still starting for its sessions", async () => {
    api.rows[0] = { ...api.rows[0], status: "INITIALIZING" };
    visit("/workspaces/starter");
    render(<App />);
    expect(await screen.findByText("Starting the workspace")).toBeInTheDocument();
    expect(api.fetchFn.mock.calls.map(([url]) => String(url))).not.toContainEqual(
      expect.stringContaining("/sessions"),
    );
  });

  it("removes superseded replies when another tab refreshes the conversation", async () => {
    api.sessions.set("starter", [{ id: "shared", title: "Shared", path: "/p", createdAt: new Date().toISOString() }]);
    api.messages.set("shared", [{ id: "old", role: "assistant", parts: [{ id: "old-part", type: "text", text: "Superseded answer", tool: null, status: null }] }]);
    visit("/workspaces/starter/sessions/shared");
    await renderLoaded();
    await screen.findByText("Superseded answer");
    api.messages.set("shared", []);
    FakeEventSource.emitSession("refresh", {});
    await waitFor(() => expect(screen.queryByText("Superseded answer")).not.toBeInTheDocument());
    expect(screen.getByRole("heading", { name: "What should the agent do?" })).toBeInTheDocument();
  });

  it("edits an earlier user message and replaces later history", async () => {
    const user = userEvent.setup();
    api.sessions.set("starter", [{ id: "edit-chat", title: "Editing", path: "/p", createdAt: new Date().toISOString() }]);
    const part = (text: string) => [{ id: text, type: "text" as const, text, tool: null, status: null }];
    api.messages.set("edit-chat", [
      { id: "first", role: "user", parts: part("Original question") },
      { id: "answer", role: "assistant", parts: part("Old reply") },
      { id: "later", role: "user", parts: part("Later question") },
    ]);
    visit("/workspaces/starter/sessions/edit-chat");
    await renderLoaded();
    await screen.findByText("Old reply");
    expect(screen.getAllByRole("button", { name: "Edit message" })).toHaveLength(2);
    await user.click(screen.getAllByRole("button", { name: "Edit message" })[0]);
    const input = screen.getByRole("textbox", { name: "Edit message" });
    await user.clear(input);
    await user.type(input, "Revised question");
    await user.click(screen.getByRole("button", { name: "Save & regenerate" }));
    expect(await screen.findByText("Revised question")).toBeInTheDocument();
    expect(screen.queryByText("Old reply")).not.toBeInTheDocument();
    expect(screen.queryByText("Later question")).not.toBeInTheDocument();
    expect(api.prompts).toContainEqual({ sessionId: "edit-chat", text: "Revised question" });
    FakeEventSource.emitSession("status", { busy: false });
    await user.click(screen.getByRole("button", { name: "Edit message" }));
    api.state.failEditAfterTruncate = true;
    await user.click(screen.getByRole("button", { name: "Save & regenerate" }));
    expect(await screen.findByText(/Could not edit the message/)).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Edit message" })).toHaveValue("Revised question");
    await user.click(screen.getByRole("button", { name: "Cancel" }));
  });

  it("recovers a pending question on opening chat, retains a failed answer and resumes after submission", async () => {
    const user = userEvent.setup();
    api.sessions.set("starter", [{ id: "question-chat", title: "Question", path: "/project", createdAt: "2026-01-01" }]);
    api.forms.set("question-chat", [{ id: "frm_age", title: "Your age", fields: [{ key: "age", title: "How old are you?", type: "integer", required: true, minimum: 0 }] }]);
    visit("/workspaces/starter/sessions/question-chat");
    await renderLoaded();
    const age = await screen.findByRole("spinbutton", { name: /How old are you/ });
    expect(screen.queryByText("Working…")).not.toBeInTheDocument();
    await user.type(age, "35");
    api.state.failAnswer = true;
    await user.click(screen.getByRole("button", { name: "Submit answer" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("Could not send your response");
    expect(age).toHaveValue(35);
    api.state.failAnswer = false;
    await user.click(screen.getByRole("button", { name: "Submit answer" }));
    await waitFor(() => expect(screen.queryByRole("spinbutton")).not.toBeInTheDocument());
    expect(api.answers).toContainEqual({ sessionId: "question-chat", formId: "frm_age", answer: { age: 35 } });
    expect(api.prompts).toEqual([]);
    FakeEventSource.emitSession("status", { busy: false });
    expect(screen.getByRole("textbox", { name: "Message" })).toBeEnabled();
  });

  it("shows streamed questions and clears them when dismissed or answered in another client", async () => {
    const user = userEvent.setup();
    api.sessions.set("starter", [{ id: "question-chat", title: "Question", path: "/project", createdAt: "2026-01-01" }]);
    visit("/workspaces/starter/sessions/question-chat");
    await renderLoaded();
    await screen.findByRole("textbox", { name: "Message" });
    const question = { id: "frm_choice", title: "Choose a color", fields: [{ key: "color", type: "string" as const }] };
    api.forms.set("question-chat", [question]);
    FakeEventSource.emitSession("forms", {});
    await user.click(await screen.findByRole("button", { name: "Dismiss question" }));
    await waitFor(() => expect(api.answers).toContainEqual({ sessionId: "question-chat", formId: "frm_choice" }));
    api.forms.set("question-chat", [question]);
    FakeEventSource.emitSession("forms", {});
    await screen.findByRole("button", { name: "Submit answer" });
    api.forms.set("question-chat", []);
    FakeEventSource.emitSession("forms", {});
    await waitFor(() => expect(screen.queryByRole("button", { name: "Submit answer" })).not.toBeInTheDocument());
  });

  it("chooses the agent's model from a searchable list, and goes back to the default", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await user.click(await screen.findByRole("button", { name: /Model:/ }));
    const model = await screen.findByRole("radiogroup", { name: "Model" });
    const defaultModel = within(model).getByRole("radio", { name: /Default — Claude Sonnet 5.5/ });
    expect(defaultModel).toBeChecked();
    expect(within(defaultModel).getByText("Active")).toBeInTheDocument();
    expect(within(model).getAllByRole("radio")[0]).toBe(defaultModel);
    expect(within(model).getByRole("radio", { name: /Claude Haiku 5.5/ })).toHaveTextContent(
      "200K context · $1 / $5",
    );
    expect(within(model).getByRole("radio", { name: /GPT Free/ })).toHaveTextContent("free");

    await user.type(screen.getByRole("textbox", { name: "Search models" }), "haiku");
    expect(within(model).getAllByRole("radio")).toHaveLength(1);
    await user.click(within(model).getByRole("radio", { name: /Claude Haiku 5.5/ }));
    await waitFor(() =>
      expect(within(model).getByRole("radio", { name: /Claude Haiku 5.5/ })).toBeChecked(),
    );
    const activeModel = within(model).getByRole("radio", { name: /Claude Haiku 5.5/ });
    expect(within(model).getAllByRole("radio")[0]).toBe(activeModel);
    expect(within(activeModel).getByText("Active")).toBeInTheDocument();
    expect(api.rows[0].model).toBe("anthropic/claude-haiku-5.5");
    expect(screen.getByRole("region", { name: "Model" })).toHaveTextContent("Now: Claude Haiku 5.5");

    await user.clear(screen.getByRole("textbox", { name: "Search models" }));
    await user.type(screen.getByRole("textbox", { name: "Search models" }), "nothing like it");
    expect(within(model).getByText(/No model matches/)).toBeInTheDocument();
    await user.clear(screen.getByRole("textbox", { name: "Search models" }));
    await user.click(within(model).getByRole("radio", { name: /Default/ }));
    await waitFor(() => expect(api.rows[0].model).toBeNull());
  });

  it("keeps models out of settings and reports catalogue errors in chat", async () => {
    const user = userEvent.setup();
    api.state.harnessDown = true;
    await renderLoaded();
    await user.click(await screen.findByRole("button", { name: /Model:/ }));
    expect(await screen.findByText("Could not load the models")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Done" }));
    await openSettings(user);
    expect(screen.queryByRole("region", { name: "Model" })).not.toBeInTheDocument();
  });

  it("adds an MCP server with a header, shows it connected, and removes it", async () => {
    const user = userEvent.setup();
    await renderLoaded();
    await openSettings(user, "mcp");
    const panel = screen.getByRole("region", { name: "MCP servers" });
    const form = within(panel).getByRole("form", { name: "Add an MCP server" });
    await user.type(within(form).getByRole("textbox", { name: "Name" }), "github");
    await user.type(within(form).getByLabelText("URL"), "https://mcp.test/github");
    await user.click(within(form).getByRole("button", { name: "Add header" }));
    await user.click(within(form).getByRole("button", { name: "Add header" }));
    await user.click(within(form).getByRole("button", { name: "Remove header 2" }));
    await user.type(within(form).getByLabelText("Header 1 name"), "Authorization");
    await user.type(within(form).getByLabelText("Header 1 value"), "Bearer {{env:GITHUB_TOKEN}");
    await user.click(within(form).getByRole("button", { name: "Add server" }));

    const row = (await within(panel).findByText("github")).closest("li")!;
    expect(row).toHaveTextContent("github");
    expect(row).toHaveTextContent("Connected");
    expect(within(form).getByRole("textbox", { name: "Name" })).toHaveValue("");
    expect(within(form).queryByLabelText("Header 1 name")).not.toBeInTheDocument();

    await user.click(within(panel).getByRole("button", { name: "Remove github" }));
    await waitFor(() => expect(within(panel).queryByText("github")).not.toBeInTheDocument());
    expect(api.mcp.get("starter")).toEqual([]);
  });

  it("adds every server of pasted mcpServers JSON and names the ones refused", async () => {
    api.mcp.set("starter", [{ name: "github", status: "connected" }]);
    const user = userEvent.setup();
    await renderLoaded();
    await openSettings(user, "mcp");
    const panel = screen.getByRole("region", { name: "MCP servers" });
    await user.click(within(panel).getByRole("button", { name: "JSON" }));
    const form = within(panel).getByRole("form", { name: "Add MCP servers from JSON" });
    const config = within(form).getByRole("textbox", { name: "MCP config" });

    await user.click(config);
    await user.paste("{ not json");
    await user.click(within(form).getByRole("button", { name: "Add servers" }));
    expect(config).toHaveAccessibleDescription("This is not valid JSON");

    await user.clear(config);
    await user.paste(
      JSON.stringify({
        mcpServers: {
          remote: { type: "http", url: "https://mcp.browserbase.com/mcp" },
          browserbase: { command: "npx", args: ["@browserbasehq/mcp"], env: { BROWSERBASE_API_KEY: "" } },
          github: { url: "https://mcp.test/github" },
        },
      }),
    );
    await user.click(within(form).getByRole("button", { name: "Add servers" }));

    await waitFor(() =>
      expect(config).toHaveAccessibleDescription("github: The workspace already has a server of that name"),
    );
    expect(within(panel).getByText("remote")).toBeInTheDocument();
    expect(within(panel).getByText("browserbase")).toBeInTheDocument();
    expect(api.mcpPosted).toEqual([
      { name: "remote", url: "https://mcp.browserbase.com/mcp", headers: {} },
      { name: "browserbase", command: "npx", args: ["@browserbasehq/mcp"], env: { BROWSERBASE_API_KEY: "" } },
      { name: "github", url: "https://mcp.test/github", headers: {} },
    ]);
  });

  it("shows and removes an existing OpenCode server with a non-slug name", async () => {
    api.mcp.set("starter", [{ name: "Local.Tools", status: "connected" }]);
    const user = userEvent.setup();
    await renderLoaded();
    await openSettings(user, "mcp");
    const panel = screen.getByRole("region", { name: "MCP servers" });
    expect(await within(panel).findByText("Local.Tools")).toBeInTheDocument();
    await user.click(within(panel).getByRole("button", { name: "Remove Local.Tools" }));
    await waitFor(() => expect(within(panel).queryByText("Local.Tools")).not.toBeInTheDocument());
  });

  it("checks an MCP server before sending it, and says why the API refused one", async () => {
    api.mcp.set("starter", [{ name: "github", status: "failed" }]);
    const user = userEvent.setup();
    await renderLoaded();
    await openSettings(user, "mcp");
    const panel = screen.getByRole("region", { name: "MCP servers" });
    expect(await within(panel).findByText("Failed")).toBeInTheDocument();
    const name = within(panel).getByRole("textbox", { name: "Name" });
    const url = within(panel).getByLabelText("URL");

    await user.type(name, "Bad Name");
    await user.type(url, "https://x.test");
    await user.click(within(panel).getByRole("button", { name: "Add server" }));
    expect(name).toHaveAccessibleDescription("Use lowercase letters, digits, - and _");

    await user.clear(name);
    await user.type(name, "x");
    await user.clear(url);
    await user.type(url, "ftp://x.test");
    await user.click(within(panel).getByRole("button", { name: "Add server" }));
    expect(name).toHaveAccessibleDescription("The URL must start with http:// or https://");

    await user.clear(name);
    await user.type(name, "github");
    await user.clear(url);
    await user.type(url, "https://x.test");
    await user.click(within(panel).getByRole("button", { name: "Add server" }));
    await waitFor(() => expect(name).toHaveAccessibleDescription("The workspace already has a server of that name"));

    await user.clear(name);
    await user.type(name, "other");
    await user.clear(url);
    await user.type(url, "https://invalid.test");
    await user.click(within(panel).getByRole("button", { name: "Add server" }));
    await waitFor(() => expect(name).toHaveAccessibleDescription("Check the URL, command, header and env names, and that values reference secrets"));

    api.state.fail = 500;
    await user.click(within(panel).getByRole("button", { name: "Add server" }));
    await waitFor(() => expect(name).toHaveAccessibleDescription("Could not add the server"));
    await user.click(within(panel).getByRole("button", { name: "Remove github" }));
    expect(await within(panel).findByText("Could not remove github")).toBeInTheDocument();
  });
});

describe("signing in", () => {
  /** Signed out at `path`, with every navigation to Auth0 recorded rather than followed. */
  async function signedOutAt(path = "/") {
    api.auth.signedIn = false;
    globalThis.history.replaceState(null, "", path);
    const opened = vi.spyOn(browser, "open").mockImplementation(() => {});
    render(<App />);
    await waitFor(() => expect(screen.queryByRole("status", { name: "Loading" })).not.toBeInTheDocument());
    return opened;
  }

  it("goes straight on to Auth0 when no one is signed in", async () => {
    const opened = await signedOutAt();
    await waitFor(() => expect(opened).toHaveBeenCalledWith("/api/v1/oauth2/authorization/auth0"));
    expect(screen.getByRole("status", { name: "Taking you to sign in" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Sign in" })).not.toBeInTheDocument();
  });

  it("offers a card instead of redirecting again when it comes straight back signed out", async () => {
    localStorage.setItem("workspaced:sign-in-redirect", String(Date.now()));
    const opened = await signedOutAt();
    const user = userEvent.setup();
    expect(screen.getByRole("region", { name: "Sign in" })).toBeInTheDocument();
    expect(opened).not.toHaveBeenCalled();

    await user.click(screen.getByRole("button", { name: "Create account" }));
    expect(opened).toHaveBeenCalledWith("/api/v1/oauth2/authorization/auth0?signup");
    expect(screen.getByRole("button", { name: "Sign in" })).toBeDisabled();
  });

  it("explains a failed sign-in once, without redirecting, and signs in from there", async () => {
    const opened = await signedOutAt("/login?error=failed");
    const user = userEvent.setup();
    expect(screen.getByRole("alert")).toHaveTextContent("Sign-in didn't work. Try again.");
    // Dropped from the URL, so a reload does not repeat it; the card stays until the user acts.
    expect(globalThis.location.pathname + globalThis.location.search).toBe("/");
    expect(opened).not.toHaveBeenCalled();

    await user.click(screen.getByRole("button", { name: "Sign in" }));
    expect(opened).toHaveBeenCalledWith("/api/v1/oauth2/authorization/auth0");
  });

  it("asks a new account to check its email, without redirecting", async () => {
    const opened = await signedOutAt("/verify-email");
    const card = screen.getByRole("region", { name: "Check your email" });
    expect(card).toHaveTextContent("We sent a verification link to your email address");
    expect(globalThis.location.pathname).toBe("/");
    expect(opened).not.toHaveBeenCalled();
  });

  it.each([
    ["Sign in", "/api/v1/oauth2/authorization/auth0"],
    ["Use a different account", "/api/v1/oauth2/authorization/auth0?signup"],
  ])("leaves the verification card with %s", async (label, url) => {
    const opened = await signedOutAt("/verify-email");
    await userEvent.setup().click(screen.getByRole("button", { name: label }));
    expect(opened).toHaveBeenCalledWith(url);
  });

  it.each([
    [204, "Sent again.", true],
    [429, "Wait a minute before asking again.", true],
    [401, "Sign in again to get a new email.", false],
    [500, "Could not send the email", true],
  ])("reports a verification email resend answered %i", async (status, message, canRetry) => {
    await signedOutAt("/verify-email");
    api.auth.resendStatus = status;
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "Resend email" }));
    expect(await screen.findByText(message, { exact: false })).toBeInTheDocument();
    expect(api.auth.resends).toBe(1);
    expect(api.fetchFn).toHaveBeenCalledWith("/api/v1/auth/verification-email", expect.objectContaining({ method: "POST", headers: expect.objectContaining({ "X-XSRF-TOKEN": "csrf-token" }) }));
    // A 401 means only a new sign-in can send another, so that is all the card offers.
    expect(screen.queryByRole("button", { name: "Resend email" }) !== null).toBe(canRetry);
    expect(screen.getByRole("button", { name: "Sign in" })).toBeEnabled();
  });

  it("says when the API cannot be reached instead of redirecting", async () => {
    const opened = vi.spyOn(browser, "open").mockImplementation(() => {});
    api.fetchFn.mockImplementation(async () => {
      throw new TypeError("Failed to fetch");
    });
    render(<App />);
    expect(await screen.findByRole("alert")).toHaveTextContent("The API could not be reached");
    expect(opened).not.toHaveBeenCalled();
  });

  it("shows a card when Back from Auth0 restores the page mid-redirect", async () => {
    const opened = await signedOutAt();
    await waitFor(() => expect(opened).toHaveBeenCalledTimes(1));
    act(() => {
      globalThis.dispatchEvent(new PageTransitionEvent("pageshow", { persisted: true }));
    });
    expect(screen.getByRole("button", { name: "Sign in" })).toBeEnabled();
    expect(opened).toHaveBeenCalledTimes(1);
  });

  it("signs out from the account menu, then ends the Auth0 session too", async () => {
    const opened = vi.spyOn(browser, "open").mockImplementation(() => {});
    const user = userEvent.setup();
    render(<App />);
    await screen.findAllByRole("button", { name: "Starter" });
    await user.click(screen.getByRole("button", { name: "Account menu" }));
    await user.click(screen.getByRole("menuitem", { name: "Logout" }));
    expect(await screen.findByRole("status", { name: "Signing out" })).toBeInTheDocument();
    expect(api.auth.signedIn).toBe(false);
    // Only to Auth0's logout: a sign-in redirect as well would override it.
    expect(opened.mock.calls).toEqual([["/api/v1/auth/end-session"]]);
  });

  it("signs out here even when the API cannot end the session", async () => {
    const opened = vi.spyOn(browser, "open").mockImplementation(() => {});
    const user = userEvent.setup();
    render(<App />);
    await screen.findAllByRole("button", { name: "Starter" });
    api.auth.failLogout = true;
    await user.click(screen.getByRole("button", { name: "Account menu" }));
    await user.click(screen.getByRole("menuitem", { name: "Logout" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("Sign-out didn't finish");
    expect(opened).not.toHaveBeenCalled();
  });

  it("returns to sign-in when the API stops accepting the session", async () => {
    const opened = vi.spyOn(browser, "open").mockImplementation(() => {});
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByRole("button", { name: "Starter" }));
    // Let the workspace page finish loading, so the next request to meet the 401 is the
    // one Settings makes rather than a reply already in flight.
    await screen.findByText(/No sessions yet/);
    api.state.fail = 401;
    await user.click(screen.getByRole("button", { name: "Actions for Starter" }));
    await user.click(screen.getByRole("menuitem", { name: "Settings" }));
    await waitFor(() => expect(opened).toHaveBeenCalledWith("/api/v1/oauth2/authorization/auth0"));
  });
});
