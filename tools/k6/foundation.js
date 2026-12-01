import { check } from "k6";
import http from "k6/http";

export const options = {
  vus: 1,
  iterations: 3,
  thresholds: { checks: ["rate==1"] },
};

export default function () {
  const response = http.get(`${__ENV.APP_URL}/actuator/health/readiness`);
  check(response, {
    "readiness returns 200 UP": (result) =>
      result.status === 200 && result.json("status") === "UP",
  });
}
