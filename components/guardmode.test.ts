import { guardMode, showsParts } from "./guardmode";

const off = { overlay: false, usageAccess: false, accessibilityEnabled: false, accessibilityRunning: false };

describe("guardMode", () => {
  it("keeps an old install on the accessibility service in Precise without Usage access", () => {
    expect(
      guardMode({ ...off, overlay: true, accessibilityEnabled: true, accessibilityRunning: true })
    ).toBe("precise");
  });

  it("is Standard with the overlay and Usage access, accessibility off", () => {
    expect(guardMode({ ...off, overlay: true, usageAccess: true })).toBe("standard");
  });

  it("prefers Precise when the service runs and Usage access is granted too", () => {
    expect(
      guardMode({ ...off, overlay: true, usageAccess: true, accessibilityRunning: true })
    ).toBe("precise");
  });

  it("is Precise as soon as the service is enabled, before its heartbeat lands", () => {
    const enabled = { ...off, overlay: true, accessibilityEnabled: true };
    expect(guardMode(enabled)).toBe("precise");
    expect(guardMode({ ...enabled, usageAccess: true })).toBe("precise");
  });

  it("is not set up without the overlay, whatever else is granted", () => {
    expect(guardMode({ ...off, usageAccess: true })).toBe("none");
    expect(
      guardMode({ overlay: false, usageAccess: true, accessibilityEnabled: true, accessibilityRunning: true })
    ).toBe("none");
  });

  it("is not set up with the overlay alone (Usage access revoked)", () => {
    expect(guardMode({ ...off, overlay: true })).toBe("none");
  });

  it("is not set up without a status", () => {
    expect(guardMode(null)).toBe("none");
  });
});

describe("showsParts", () => {
  it("shows the parts of Instagram and YouTube only in Precise", () => {
    expect(showsParts("precise")).toBe(true);
    expect(showsParts("standard")).toBe(false);
    expect(showsParts("none")).toBe(false);
  });
});
