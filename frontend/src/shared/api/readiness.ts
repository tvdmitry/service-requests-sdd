export async function checkReadiness(signal: AbortSignal): Promise<boolean> {
  const response = await fetch("/actuator/health/readiness", {
    headers: { Accept: "application/json" },
    cache: "no-store",
    signal,
  });
  if (!response.ok) return false;
  const body: unknown = await response.json();
  return (
    typeof body === "object" &&
    body !== null &&
    "status" in body &&
    body.status === "UP"
  );
}
