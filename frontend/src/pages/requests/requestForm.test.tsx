import { describe, expect, it } from "vitest";
import { formFields, validateForm } from "./requestForm";

const now = Date.parse("2026-12-02T12:00:00.000Z");
const fields = formFields({
  projectId: "00000000-0000-4000-8000-000000000101",
  serviceCode: "TRANSPORT",
  description: "Поездка",
  requestedDueAt: "2026-12-03T22:00:00.000Z",
  details: {
    pickup: "Пункт А",
    destination: "Пункт Б",
    tripAt: "2026-12-03T22:00:00.000Z",
    passengerCount: 1,
  },
});

function validateAddresses(pickup: string, destination: string) {
  return validateForm(
    { ...fields, "details.pickup": pickup, "details.destination": destination },
    now,
  );
}

describe("transport address validation", () => {
  it.each([
    ["\u00a0Площадка ", "пЛОЩАДКА"],
    ["ΟΣ", "Οσ"],
    ["Οσ", "Ος"],
    ["I", "ı"],
    ["İ", "i"],
    ["𐐀", "𐐨"],
    ["ß", "ẞ"],
    ["𐐀".repeat(200), "𐐨".repeat(200)],
  ])("rejects equivalent addresses %s and %s", (pickup, destination) => {
    expect(validateAddresses(pickup, destination)).toEqual({
      errors: {
        "details.destination":
          "Адреса отправления и назначения должны различаться.",
      },
    });
  });

  it.each([
    ["ΟΣ", "ΟΔ"],
    ["ß", "SS"],
    ["İ", "i\u0307"],
    ["é", "e\u0301"],
    ["\u1c89", "\u1c8a"],
    ["Пункт  А", "Пункт А"],
    ["Пункт .", "Пункт А"],
  ])("preserves distinct addresses %s and %s", (pickup, destination) => {
    expect(validateAddresses(pickup, destination)).toMatchObject({
      input: { details: { pickup, destination } },
    });
  });

  it.each(["\u00a0", "𐐨".repeat(201)])(
    "reports a length error for an invalid address",
    (destination) => {
      expect(validateAddresses("𐐀".repeat(201), destination)).toEqual({
        errors: {
          "details.pickup": "Введите от 1 до 200 символов.",
          "details.destination": "Введите от 1 до 200 символов.",
        },
      });
    },
  );
});
