import { render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { WorkspaceStatusView } from "../src/components/pages/WorkspaceStatusView";
import type { StartupStep, Workspace } from "../src/hooks/useWorkspaces";

const base: Workspace = {
  id: "w1",
  name: "Research",
  modelProvider: "openrouter",
  model: null,
  timeZone: "UTC",
  status: "INITIALIZING",
  restartRequired: false,
};

function view(step: StartupStep | null) {
  return <WorkspaceStatusView workspace={{ ...base, startupStep: step }} deleting={false} />;
}

function active() {
  const list = screen.getByRole("list", { name: "Startup steps" });
  return within(list).getAllByRole("listitem").find((item) => item.getAttribute("aria-current") === "step")?.textContent;
}

describe("workspace startup progress", () => {
  it("names the step the workspace is at and never moves back", () => {
    const { rerender } = render(view(null));
    expect(active()).toContain("Preparing your cloud computer");

    rerender(view("HARNESS_INSTALL"));
    expect(active()).toContain("Installing the assistant");
    expect(screen.getByText("Booting the VM").closest("li")?.textContent).toContain("Done");

    // A supervisor that updated itself reports its first step again.
    rerender(view("SUPERVISOR_CHECK"));
    expect(active()).toContain("Installing the assistant");
  });

  it("stays a restart once the step moves past RESTARTING", () => {
    const { rerender } = render(view("RESTARTING"));
    expect(screen.getByRole("heading", { name: "Restarting your workspace" })).toBeTruthy();

    rerender(view("PROFILE_CHECK"));
    expect(screen.getByRole("heading", { name: "Restarting your workspace" })).toBeTruthy();
    expect(active()).toContain("Checking the AI connector profile");
    expect(screen.queryByText("Booting the VM")).toBeNull();
  });
});
