import {
  isUuid,
  type IssueType,
  type RequestInput,
} from "../../shared/api/requests";

export const issueTypes: Record<IssueType, string> = {
  HARDWARE: "Оборудование",
  SOFTWARE: "Программное обеспечение",
  ACCESS: "Доступ",
};

export type FormFields = {
  projectId: string;
  serviceCode: string;
  description: string;
  requestedDueAt: string;
  "details.issueType": string;
  "details.locationOrSystem": string;
  "details.impact": string;
  "details.pickup": string;
  "details.destination": string;
  "details.tripAt": string;
  "details.passengerCount": string;
};

const emptyFields: FormFields = {
  projectId: "",
  serviceCode: "",
  description: "",
  requestedDueAt: "",
  "details.issueType": "",
  "details.locationOrSystem": "",
  "details.impact": "",
  "details.pickup": "",
  "details.destination": "",
  "details.tripAt": "",
  "details.passengerCount": "",
};

export function formFields(input?: RequestInput): FormFields {
  if (!input) return emptyFields;
  const form = {
    ...emptyFields,
    projectId: input.projectId,
    serviceCode: input.serviceCode,
    description: input.description,
    requestedDueAt: localDate(input.requestedDueAt),
  };
  if (input.serviceCode === "IT_SUPPORT") {
    return {
      ...form,
      "details.issueType": input.details.issueType,
      "details.locationOrSystem": input.details.locationOrSystem,
      "details.impact": input.details.impact,
    };
  }
  return {
    ...form,
    "details.pickup": input.details.pickup,
    "details.destination": input.details.destination,
    "details.tripAt": localDate(input.details.tripAt),
    "details.passengerCount": String(input.details.passengerCount),
  };
}

function localDate(utc: string) {
  const date = new Date(utc);
  const local = new Date(date.getTime() - date.getTimezoneOffset() * 60_000);
  return local.toISOString().slice(0, -1);
}

export function validateForm(
  fields: FormFields,
  now: number,
): { input: RequestInput } | { errors: Record<string, string> } {
  const errors: Record<string, string> = {};

  function text(field: keyof FormFields, max: number) {
    const value = fields[field].replace(
      /^\p{White_Space}+|\p{White_Space}+$/gu,
      "",
    );
    if (!value || Array.from(value).length > max) {
      errors[field] = `Введите от 1 до ${max} символов.`;
    }
    return value;
  }

  function date(field: "requestedDueAt" | "details.tripAt") {
    const value = fields[field];
    const parsed = new Date(value);
    if (
      !Number.isFinite(parsed.getTime()) ||
      localDate(parsed.toISOString()).slice(0, value.length) !== value
    ) {
      errors[field] = "Укажите действительную дату и время.";
      return "";
    }
    if (parsed.getTime() <= now)
      errors[field] = "Укажите дату и время в будущем.";
    return parsed.toISOString();
  }

  if (!fields.projectId) errors.projectId = "Выберите проект.";
  const serviceCode = fields.serviceCode;
  if (serviceCode !== "IT_SUPPORT" && serviceCode !== "TRANSPORT") {
    errors.serviceCode = "Выберите услугу.";
  }
  const common = {
    projectId: fields.projectId,
    description: text("description", 2000),
    requestedDueAt: date("requestedDueAt"),
  };
  if (serviceCode === "IT_SUPPORT") {
    const issueType = fields["details.issueType"];
    if (!Object.hasOwn(issueTypes, issueType)) {
      errors["details.issueType"] = "Выберите тип проблемы.";
    }
    const details = {
      issueType: issueType as IssueType,
      locationOrSystem: text("details.locationOrSystem", 200),
      impact: text("details.impact", 500),
    };
    return Object.keys(errors).length
      ? { errors }
      : { input: { ...common, serviceCode, details } };
  }
  if (serviceCode === "TRANSPORT") {
    const pickup = text("details.pickup", 200);
    const destination = text("details.destination", 200);
    if (pickup && pickup.toLowerCase() === destination.toLowerCase()) {
      errors["details.destination"] =
        "Адреса отправления и назначения должны различаться.";
    }
    const tripAt = date("details.tripAt");
    if (tripAt && common.requestedDueAt && tripAt < common.requestedDueAt) {
      errors["details.tripAt"] =
        "Поездка должна начаться в срок готовности или позже.";
    }
    const passengers = fields["details.passengerCount"];
    const passengerCount = Number(passengers);
    if (
      !/^[0-9]+$/.test(passengers) ||
      passengerCount < 1 ||
      passengerCount > 50
    ) {
      errors["details.passengerCount"] = "Укажите целое число от 1 до 50.";
    }
    const details = { pickup, destination, tripAt, passengerCount };
    return Object.keys(errors).length
      ? { errors }
      : { input: { ...common, serviceCode, details } };
  }
  return { errors };
}

export type Intent = { key: string; input: RequestInput };

export function newIntent(input: RequestInput): Intent {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  const view = new DataView(bytes.buffer);
  view.setUint8(6, (view.getUint8(6) & 0x0f) | 0x40);
  view.setUint8(8, (view.getUint8(8) & 0x3f) | 0x80);
  const hex = Array.from(bytes, (byte) =>
    byte.toString(16).padStart(2, "0"),
  ).join("");
  const key = [
    hex.slice(0, 8),
    hex.slice(8, 12),
    hex.slice(12, 16),
    hex.slice(16, 20),
    hex.slice(20),
  ].join("-");
  return { key, input };
}

export function readIntent(storageKey: string): Intent | null {
  const saved = localStorage.getItem(storageKey);
  if (!saved) return null;
  try {
    const intent = JSON.parse(saved) as Intent;
    if (typeof intent.key === "string" && isUuid(intent.key) && intent.input) {
      formFields(intent.input);
      return intent;
    }
  } catch {
    // Invalid local data cannot be recovered as a request.
  }
  localStorage.removeItem(storageKey);
  return null;
}
