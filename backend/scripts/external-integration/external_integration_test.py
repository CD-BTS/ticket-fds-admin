#!/usr/bin/env python3
"""Independent external-service integration test for BTS (#72).

Acts as two unrelated external ticketing services ("A" and "B") and talks to BTS only through
its REST API. No Demo Ticketing code is used and nothing is written to the BTS database directly:
AI assessments and Credit come from the real pipeline (scheduler -> ticket-fds-ai -> Credit).

Policy enforcement is MOCKED inside this client. It only decides "a CAPTCHA was shown / the user was
delayed / the user was blocked" and reports that to BTS. No real queue, CAPTCHA or blocking exists here.

Never run this against a Dev or Showcase BTS. It creates users, concerts and events.
Use Run-ExternalIntegrationTest.ps1, which starts a throwaway BTS with an empty tmpfs database.

Required environment variables (keys are never printed):
  BTS_BASE_URL
  IT_SERVICE_A_ID, IT_SERVICE_A_KEY, IT_ADMIN_A_KEY   (admin key scoped to service A only)
  IT_SERVICE_B_ID, IT_SERVICE_B_KEY, IT_ADMIN_B_KEY   (admin key scoped to service B only)
Optional:
  IT_AI_WAIT_SECONDS (default 120)   how long to wait for the AI scheduler
"""
import json
import os
import sys
import time
import uuid
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone

BASE = os.environ["BTS_BASE_URL"].rstrip("/")
SVC_A, KEY_A, ADMIN_A = os.environ["IT_SERVICE_A_ID"], os.environ["IT_SERVICE_A_KEY"], os.environ["IT_ADMIN_A_KEY"]
SVC_B, KEY_B, ADMIN_B = os.environ["IT_SERVICE_B_ID"], os.environ["IT_SERVICE_B_KEY"], os.environ["IT_ADMIN_B_KEY"]
AI_WAIT = int(os.environ.get("IT_AI_WAIT_SECONDS", "120"))
RUN = uuid.uuid4().hex[:8]

results = []


def call(method, path, key=None, body=None):
    headers = {"Accept": "application/json"}
    if key is not None:
        headers["X-API-Key"] = key
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(BASE + "/api/v1" + path, method=method, data=data, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=15) as res:
            status, text = res.status, res.read().decode("utf-8")
    except urllib.error.HTTPError as error:
        status, text = error.code, error.read().decode("utf-8")
    try:
        payload = json.loads(text) if text else {}
    except ValueError:
        payload = {}
    return status, payload.get("code"), payload.get("data")


def check(test_id, name, ok, detail=""):
    results.append((test_id, name, bool(ok), detail))
    print("[%s] %s %s %s" % ("PASS" if ok else "FAIL", test_id, name, ("- " + detail) if detail else ""), flush=True)
    return bool(ok)


def iso(moment):
    return moment.astimezone(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def register(service, key, external_id):
    status, _, data = call("POST", "/users", key, {"serviceId": service, "externalUserId": external_id})
    if status not in (200, 201):
        raise RuntimeError("user registration failed: %s" % status)
    return status, data


def send_event(service, key, user_id, event_type, occurred_at, metadata, booking_id=None, ticket_id=None, event_id=None):
    body = {"serviceId": service, "externalEventId": event_id or str(uuid.uuid4()), "userId": user_id,
            "eventType": event_type, "occurredAt": iso(occurred_at), "metadata": metadata}
    if booking_id:
        body["bookingId"] = booking_id
    if ticket_id:
        body["ticketId"] = ticket_id
    status, code, data = call("POST", "/events", key, body)
    return status, code, data, body


def attempt_metadata(concert_id, occurred_at, ip):
    attempt_id = str(uuid.uuid4())
    return {"attemptId": attempt_id, "transitionId": attempt_id + ":1", "concertId": concert_id, "stage": "STARTED",
            "status": "ENTERED", "sequence": 1, "source": "SERVER", "recordedAt": iso(occurred_at), "ipAddress": ip}


def booking_metadata(concert_id, ticket_id, payment, ip):
    return {"concertId": concert_id, "ticketIds": [ticket_id], "paymentIdentifier": payment, "ipAddress": ip,
            "performanceStartsAt": iso(CONCERT_START), "performanceEndsAt": iso(CONCERT_END)}


def expected_action(credit, score):
    """The published policy table (docs/api-spec.md). Used only to cross-check the response."""
    if score is None:
        return "ALLOW" if credit >= 40 else ("REQUIRE_CAPTCHA" if credit >= 20 else "DELAY")
    if credit < 20 and score >= 0.85:
        return "RESTRICT"
    if credit < 20 or score >= 0.70:
        return "DELAY"
    if credit < 40 or score >= 0.50:
        return "REQUIRE_CAPTCHA"
    return "ALLOW"


def latest_attempt(admin_key, user_id):
    status, _, data = call("GET", "/admin/users/%s/assessment-attempts?size=1&sort=attemptId,desc" % user_id, admin_key)
    if status != 200 or not data or not data.get("content"):
        return None
    return data["content"][0]


def wait_for_assessment(admin_key, user_id, booking_count):
    """Waits until the newest assessment attempt was computed from all of this user's attempts."""
    deadline = time.time() + AI_WAIT
    attempt = None
    while time.time() < deadline:
        attempt = latest_attempt(admin_key, user_id)
        if attempt and (attempt.get("features") or {}).get("bookingCount") == booking_count:
            return attempt
        time.sleep(3)
    return attempt


def wait_for_credit_calculation(admin_key, user_id, assessment_id):
    deadline = time.time() + 30
    while time.time() < deadline:
        status, _, data = call("GET", "/admin/users/%s/credit-history?size=20" % user_id, admin_key)
        for row in (data or {}).get("content", []) if status == 200 else []:
            calculation = row.get("calculation") or {}
            if calculation.get("assessmentId") == assessment_id:
                return calculation
        time.sleep(2)
    return None


NOW = datetime.now(timezone.utc)
CONCERT_START = (NOW + timedelta(days=30)).replace(microsecond=0)
CONCERT_END = CONCERT_START + timedelta(hours=2)
CONCERT_ID = "it-concert-" + RUN            # the same concert ID is used by both services on purpose
SHARED_EXTERNAL_ID = "it-member-" + RUN     # the same external user ID is used by both services on purpose
# Opaque, already-pseudonymised values (not a real card number or IP address). Both services send the same strings.
SHARED_PAYMENT = "pay-tok-" + uuid.uuid4().hex
SHARED_IP = "ip-tok-" + uuid.uuid4().hex


def main():
    print("BTS %s | services %s, %s | run %s" % (BASE, SVC_A, SVC_B, RUN), flush=True)

    # ---- T01 two service IDs with their own keys; unauthenticated callers are rejected
    status, _, _ = call("GET", "/users", KEY_A)
    status_b, _, _ = call("GET", "/users", KEY_B)
    check("T01", "both service keys authenticate", status == 200 and status_b == 200, "A=%s B=%s" % (status, status_b))
    s1, _, _ = call("GET", "/users", None)
    s2, _, _ = call("GET", "/users", "not-a-registered-key-" + RUN)
    check("T01", "missing or unknown key is rejected with 401", s1 == 401 and s2 == 401, "none=%s unknown=%s" % (s1, s2))

    # ---- T02 the same externalUserId in two services
    sa, a_macro = register(SVC_A, KEY_A, SHARED_EXTERNAL_ID)
    sb, b_same = register(SVC_B, KEY_B, SHARED_EXTERNAL_ID)
    check("T02", "same externalUserId is registered in both services", sa == 201 and sb == 201, "A=%s B=%s" % (sa, sb))
    check("T02", "the two services get different BTS user IDs", a_macro["userId"] != b_same["userId"]
          and a_macro["serviceId"] == SVC_A and b_same["serviceId"] == SVC_B)
    check("T02", "each new user starts with its own Credit 50", a_macro["creditScore"] == 50 and b_same["creditScore"] == 50)
    s_again, again = register(SVC_A, KEY_A, SHARED_EXTERNAL_ID)
    check("T02", "re-registration returns the same user (200)", s_again == 200 and again["userId"] == a_macro["userId"])

    # ---- T03 more users (kept small: 3 per service) and the concert
    _, a_peer = register(SVC_A, KEY_A, "it-peer-" + RUN)
    _, a_normal = register(SVC_A, KEY_A, "it-normal-" + RUN)
    _, b_two = register(SVC_B, KEY_B, "it-b2-" + RUN)
    _, b_three = register(SVC_B, KEY_B, "it-b3-" + RUN)
    concert = {"venue": "IT Hall", "startsAt": iso(CONCERT_START), "endsAt": iso(CONCERT_END)}
    ca, _, _ = call("PUT", "/concerts/" + CONCERT_ID, KEY_A, dict(concert, name="Service A concert"))
    cb, _, _ = call("PUT", "/concerts/" + CONCERT_ID, KEY_B, dict(concert, name="Service B concert"))
    check("T03", "both services register a concert with the same concertId", ca == 200 and cb == 200, "A=%s B=%s" % (ca, cb))

    # ---- T04 raw behaviour events. Peers first, the two users under test last, BOOKING before attempts,
    # so that any assessment that has seen all of a user's attempts has also seen every shared booking.
    base = NOW - timedelta(seconds=180)
    statuses = []

    def book(service, key, user, payment, ip, offset):
        ticket = "it-t-" + uuid.uuid4().hex[:12]
        booking = "it-b-" + uuid.uuid4().hex[:12]
        s, _, _, _ = send_event(service, key, user["userId"], "BOOKING", base + timedelta(seconds=offset),
                                booking_metadata(CONCERT_ID, ticket, payment, ip), booking_id=booking)
        statuses.append(s)
        return booking, ticket

    def attempts(service, key, user, count, gap_seconds, ip, offset):
        for index in range(count):
            at = base + timedelta(seconds=offset + index * gap_seconds)
            s, _, _, _ = send_event(service, key, user["userId"], "BOOKING_ATTEMPT", at, attempt_metadata(CONCERT_ID, at, ip))
            statuses.append(s)

    for user in (b_two, b_three):
        book(SVC_B, KEY_B, user, SHARED_PAYMENT, SHARED_IP, 20)
        attempts(SVC_B, KEY_B, user, 1, 0, SHARED_IP, 10)
    book(SVC_A, KEY_A, a_peer, SHARED_PAYMENT, SHARED_IP, 20)
    attempts(SVC_A, KEY_A, a_peer, 1, 0, SHARED_IP, 10)
    normal_booking, normal_ticket = book(SVC_A, KEY_A, a_normal, "pay-tok-" + uuid.uuid4().hex, "ip-tok-" + uuid.uuid4().hex, 20)
    attempts(SVC_A, KEY_A, a_normal, 1, 0, "ip-tok-" + uuid.uuid4().hex, 10)
    book(SVC_B, KEY_B, b_same, SHARED_PAYMENT, SHARED_IP, 20)
    attempts(SVC_B, KEY_B, b_same, 1, 0, SHARED_IP, 10)
    book(SVC_A, KEY_A, a_macro, SHARED_PAYMENT, SHARED_IP, 20)
    attempts(SVC_A, KEY_A, a_macro, 12, 0.3, SHARED_IP, 0)   # 12 attempts 0.3 s apart: automated-looking behaviour
    check("T04", "all BOOKING and BOOKING_ATTEMPT events are accepted (201)", all(s == 201 for s in statuses),
          "%d events, statuses %s" % (len(statuses), sorted(set(statuses))))

    replay_at = base + timedelta(seconds=30)
    replay_meta = attempt_metadata(CONCERT_ID, replay_at, "ip-tok-" + uuid.uuid4().hex)
    replay_id = str(uuid.uuid4())
    r1, _, first, _ = send_event(SVC_B, KEY_B, b_two["userId"], "BOOKING_ATTEMPT", replay_at, replay_meta, event_id=replay_id)
    r2, _, second, _ = send_event(SVC_B, KEY_B, b_two["userId"], "BOOKING_ATTEMPT", replay_at, replay_meta, event_id=replay_id)
    r3, c3, _, _ = send_event(SVC_B, KEY_B, b_two["userId"], "BOOKING_ATTEMPT", replay_at + timedelta(seconds=1), replay_meta, event_id=replay_id)
    check("T04", "resending the same event is idempotent, changed content is 409",
          r1 == 201 and r2 == 200 and first["eventId"] == second["eventId"] and r3 == 409, "%s/%s/%s %s" % (r1, r2, r3, c3))
    bad, bad_code, _, _ = send_event(SVC_A, KEY_A, a_normal["userId"], "BOOKING_ATTEMPT", replay_at, {"attemptId": "x"})
    check("T04", "BOOKING_ATTEMPT without the required metadata is 400", bad == 400, "%s %s" % (bad, bad_code))

    # ---- T06 real AI assessment (scheduler -> ticket-fds-ai). Nothing is inserted into the database.
    print("waiting for the AI scheduler (up to %ds per user)..." % AI_WAIT, flush=True)
    macro_attempt = wait_for_assessment(ADMIN_A, a_macro["userId"], 12)
    same_attempt = wait_for_assessment(ADMIN_B, b_same["userId"], 1)
    normal_attempt = wait_for_assessment(ADMIN_A, a_normal["userId"], 1)
    macro_features = (macro_attempt or {}).get("features") or {}
    same_features = (same_attempt or {}).get("features") or {}
    ok_macro = check("T06", "AI assessed the automated-looking user of service A (status OK)",
                     bool(macro_attempt) and macro_attempt.get("status") == "OK" and macro_features.get("bookingCount") == 12,
                     "status=%s model=%s score=%s features=%s" % ((macro_attempt or {}).get("status"),
                     (macro_attempt or {}).get("modelVersion"), (macro_attempt or {}).get("anomalyScore"), json.dumps(macro_features)))
    check("T06", "AI assessed the user of service B that has the same externalUserId (status OK)",
          bool(same_attempt) and same_attempt.get("status") == "OK",
          "score=%s features=%s" % ((same_attempt or {}).get("anomalyScore"), json.dumps(same_features)))
    check("T06", "AI assessed the ordinary user of service A (status OK)",
          bool(normal_attempt) and normal_attempt.get("status") == "OK",
          "score=%s features=%s" % ((normal_attempt or {}).get("anomalyScore"), json.dumps((normal_attempt or {}).get("features"))))
    macro_score = (macro_attempt or {}).get("anomalyScore")
    normal_score = (normal_attempt or {}).get("anomalyScore")
    check("T06", "the model flags the automated-looking user (score >= 0.5) and not the ordinary one (< 0.5)",
          macro_score is not None and normal_score is not None and macro_score >= 0.5 > normal_score,
          "macro=%s normal=%s" % (macro_score, normal_score))
    interval = macro_features.get("avgBookingInterval")
    check("T06", "interval features were computed by BTS from raw occurredAt (avg about 0.3 s)",
          interval is not None and abs(interval - 0.3) < 0.01 and macro_features.get("bookingIntervalVariance") is not None,
          "avg=%s variance=%s" % (interval, macro_features.get("bookingIntervalVariance")))

    # ---- T05 card / IP features are counted per service: 2 accounts in A, 3 in B share the same strings
    check("T05", "service A user: cardReuseCount and ipBookingDensity are 2 (not 5)",
          macro_features.get("cardReuseCount") == 2 and macro_features.get("ipBookingDensity") == 2,
          "card=%s ip=%s" % (macro_features.get("cardReuseCount"), macro_features.get("ipBookingDensity")))
    check("T05", "service B user: cardReuseCount and ipBookingDensity are 3 (not 5)",
          same_features.get("cardReuseCount") == 3 and same_features.get("ipBookingDensity") == 3,
          "card=%s ip=%s" % (same_features.get("cardReuseCount"), same_features.get("ipBookingDensity")))

    # ---- T06 Credit produced by the pipeline after the assessment
    calculation = wait_for_credit_calculation(ADMIN_A, a_macro["userId"], (macro_attempt or {}).get("assessmentId")) if ok_macro else None
    _, _, macro_now = call("GET", "/users/" + a_macro["userId"], KEY_A)
    if calculation:
        expected_ai = 40 * max(0.0, 2 * calculation["anomalyScore"] - 1)
        expected_score = int(max(0.0, min(100.0, calculation["baseCredit"] - calculation["dynamicPenalty"])) + 0.5)
        check("T06", "Credit was recalculated from that assessment with the published formula",
              abs(calculation["aiPenalty"] - expected_ai) < 1e-6 and calculation["scoreAfter"] == expected_score
              and macro_now["creditScore"] == calculation["scoreAfter"],
              "credit %s -> %s (base %.2f, ai %.2f, card %.1f, ip %.1f, variance %.1f, tier %s)" % (
                  calculation["scoreBefore"], calculation["scoreAfter"], calculation["baseCredit"], calculation["aiPenalty"],
                  calculation["cardPenalty"], calculation["ipPenalty"], calculation["variancePenalty"], calculation["tier"]))
        check("T05", "card-sharing rule input counts only service A accounts (2)", calculation["cardSharedAccounts"] == 2,
              "cardSharedAccounts=%s" % calculation["cardSharedAccounts"])
    else:
        check("T06", "Credit was recalculated from that assessment with the published formula", False, "no credit calculation found")

    # ---- T07 policy decisions
    d_status, d_code, decision = call("POST", "/users/%s/policy-decisions" % a_macro["userId"], KEY_A,
                                      {"context": "QUEUE_JOIN", "concertId": CONCERT_ID})
    decision = decision or {}
    check("T07", "policy decision is returned for the flagged user", d_status == 201 and decision.get("decisionId"),
          "action=%s credit=%s score=%s" % (decision.get("action"), decision.get("creditScore"), decision.get("anomalyScore")))
    check("T07", "the action matches the published policy table and is a sanction",
          decision.get("action") == expected_action(decision.get("creditScore", 0), decision.get("anomalyScore"))
          and decision.get("action") != "ALLOW", "action=%s" % decision.get("action"))
    n_status, _, normal_decision = call("POST", "/users/%s/policy-decisions" % a_normal["userId"], KEY_A,
                                        {"context": "BOOKING_ATTEMPT", "concertId": CONCERT_ID})
    normal_decision = normal_decision or {}
    check("T07", "the ordinary user gets ALLOW", n_status == 201 and normal_decision.get("action") == "ALLOW"
          and normal_decision.get("action") == expected_action(normal_decision.get("creditScore", 0), normal_decision.get("anomalyScore")),
          "action=%s credit=%s score=%s" % (normal_decision.get("action"), normal_decision.get("creditScore"), normal_decision.get("anomalyScore")))
    i_status, i_code, _ = call("POST", "/users/%s/policy-decisions" % a_macro["userId"], KEY_A, {"context": "LOGIN"})
    check("T07", "unsupported context is 400 INVALID_CONTEXT", i_status == 400 and i_code == "INVALID_CONTEXT", "%s %s" % (i_status, i_code))

    # ---- T08 MOCK enforcement in this client, then the real policy-application API
    action = decision.get("action")
    mock_steps = {"REQUIRE_CAPTCHA": ["CHALLENGED", "PASSED"], "DELAY": ["DELAYED"], "RESTRICT": ["BLOCKED"]}.get(action, [])
    print("mock enforcement for %s: %s (no real CAPTCHA, queue or blocking is performed)" % (action, mock_steps), flush=True)
    sent = []
    for result in mock_steps:
        body = {"serviceId": SVC_A, "externalApplicationId": "pa-%s-%s" % (decision.get("decisionId"), result),
                "userId": a_macro["userId"], "decisionId": decision.get("decisionId"), "concertId": CONCERT_ID,
                "action": action, "result": result, "appliedAt": iso(datetime.now(timezone.utc))}
        status, _, _ = call("POST", "/policy-applications", KEY_A, body)
        sent.append((status, body))
    check("T08", "mock-enforced results are recorded by the policy-application API (201)",
          bool(sent) and all(status == 201 for status, _ in sent), "%s -> %s" % (action, [b["result"] for _, b in sent]))
    if sent:
        replay_status, _, _ = call("POST", "/policy-applications", KEY_A, sent[0][1])
        wrong = dict(sent[0][1], externalApplicationId="pa-wrong-" + RUN, action="RESTRICT" if action != "RESTRICT" else "DELAY",
                     result="BLOCKED" if action != "RESTRICT" else "DELAYED")
        wrong_status, _, _ = call("POST", "/policy-applications", KEY_A, wrong)
        check("T08", "resend is 200 and an action that differs from the decision is 409", replay_status == 200 and wrong_status == 409,
              "resend=%s mismatch=%s" % (replay_status, wrong_status))
    allow_body = {"serviceId": SVC_A, "externalApplicationId": "pa-allow-" + RUN, "userId": a_normal["userId"],
                  "decisionId": normal_decision.get("decisionId"), "concertId": CONCERT_ID, "action": "ALLOW",
                  "result": "PASSED", "appliedAt": iso(datetime.now(timezone.utc))}
    allow_status, _, _ = call("POST", "/policy-applications", KEY_A, allow_body)
    check("T08", "ALLOW is not accepted as an applied sanction (400)", allow_status == 400, str(allow_status))

    # attendance: one CHECK_IN for the ordinary user (raw event -> booking history)
    checkin_status, _, _, _ = send_event(SVC_A, KEY_A, a_normal["userId"], "CHECK_IN", datetime.now(timezone.utc) - timedelta(seconds=5),
                                         {"concertId": CONCERT_ID}, booking_id=normal_booking, ticket_id=normal_ticket)
    _, _, bookings = call("GET", "/users/%s/bookings" % a_normal["userId"], KEY_A)
    statuses_now = [row["status"] for row in (bookings or {}).get("content", [])]
    check("T04", "CHECK_IN event turns the ticket into COMPLETED", checkin_status == 201 and statuses_now == ["COMPLETED"], str(statuses_now))

    # ---- T09 per-service admin data
    _, _, summary_a = call("GET", "/admin/summary?serviceId=" + SVC_A, ADMIN_A)
    _, _, summary_b = call("GET", "/admin/summary?serviceId=" + SVC_B, ADMIN_B)
    summary_a, summary_b = summary_a or {}, summary_b or {}
    check("T09", "each admin sees only its own 3 users", summary_a.get("totalUsers") == 3 and summary_b.get("totalUsers") == 3,
          "A=%s B=%s" % (summary_a.get("totalUsers"), summary_b.get("totalUsers")))
    check("T09", "event counts are per service", (summary_a.get("eventsByType") or {}).get("BOOKING") == 3
          and (summary_a.get("eventsByType") or {}).get("BOOKING_ATTEMPT") == 14
          and (summary_b.get("eventsByType") or {}).get("BOOKING") == 3
          and (summary_b.get("eventsByType") or {}).get("BOOKING_ATTEMPT") == 4,
          "A=%s B=%s" % (json.dumps(summary_a.get("eventsByType")), json.dumps(summary_b.get("eventsByType"))))
    sanctions_a, sanctions_b = summary_a.get("sanctions") or {}, summary_b.get("sanctions") or {}
    check("T09", "applied sanctions appear for service A only", sanctions_a.get("recorded") is True
          and sanctions_a.get("appliedUserCount") == 1 and sanctions_b.get("recorded") is False,
          "A=%s B.recorded=%s" % (json.dumps(sanctions_a), sanctions_b.get("recorded")))
    _, _, list_a = call("GET", "/admin/users?serviceId=%s&size=100" % SVC_A, ADMIN_A)
    ids_a = {row["userId"] for row in (list_a or {}).get("content", [])}
    check("T09", "admin user list of A contains exactly A's users",
          ids_a == {a_macro["userId"], a_peer["userId"], a_normal["userId"]}, "%d users" % len(ids_a))
    _, _, detail_a = call("GET", "/admin/concerts/%s?serviceId=%s" % (CONCERT_ID, SVC_A), ADMIN_A)
    _, _, detail_b = call("GET", "/admin/concerts/%s?serviceId=%s" % (CONCERT_ID, SVC_B), ADMIN_B)
    detail_a, detail_b = detail_a or {}, detail_b or {}
    check("T09", "the same concertId resolves to each service's own concert and attempt counts",
          (detail_a.get("concert") or {}).get("name") == "Service A concert" and detail_a.get("bookingAttemptCount") == 14
          and (detail_b.get("concert") or {}).get("name") == "Service B concert" and detail_b.get("bookingAttemptCount") == 4,
          "A=%s/%s B=%s/%s" % ((detail_a.get("concert") or {}).get("name"), detail_a.get("bookingAttemptCount"),
                               (detail_b.get("concert") or {}).get("name"), detail_b.get("bookingAttemptCount")))

    # ---- T10 one service cannot reach another service's data
    a_id = a_macro["userId"]
    denied = {
        "B reads A's user": (call("GET", "/users/" + a_id, KEY_B)[0], 404),
        "B reads A's credit": (call("GET", "/users/%s/credit" % a_id, KEY_B)[0], 404),
        "B reads A's events": (call("GET", "/users/%s/events" % a_id, KEY_B)[0], 404),
        "B reads A's bookings": (call("GET", "/users/%s/bookings" % a_id, KEY_B)[0], 404),
        "B re-evaluates A's credit": (call("POST", "/users/%s/credit/evaluate" % a_id, KEY_B, {})[0], 404),
        "B requests a policy decision for A's user": (call("POST", "/users/%s/policy-decisions" % a_id, KEY_B, {"context": "QUEUE_JOIN"})[0], 403),
        "B sends an event for A's user": (send_event(SVC_B, KEY_B, a_id, "BOOKING_ATTEMPT", NOW, attempt_metadata(CONCERT_ID, NOW, "x"))[0], 404),
        "B sends an event claiming serviceId A": (send_event(SVC_A, KEY_B, a_id, "BOOKING_ATTEMPT", NOW, attempt_metadata(CONCERT_ID, NOW, "x"))[0], 403),
        "B registers a user claiming serviceId A": (call("POST", "/users", KEY_B, {"serviceId": SVC_A, "externalUserId": "it-x-" + RUN})[0], 403),
        "B's admin selects service A": (call("GET", "/admin/summary?serviceId=" + SVC_A, ADMIN_B)[0], 403),
        "B's admin reads A's user": (call("GET", "/admin/users/" + a_id, ADMIN_B)[0], 404),
        "B's admin reads A's concert": (call("GET", "/admin/concerts/%s?serviceId=%s" % (CONCERT_ID, SVC_A), ADMIN_B)[0], 403),
        "service key calls an admin API": (call("GET", "/admin/summary?serviceId=" + SVC_A, KEY_A)[0], 403),
        "admin key calls a service API": (call("GET", "/users", ADMIN_A)[0], 403),
    }
    for name, (actual, expected) in denied.items():
        check("T10", name + " -> " + str(expected), actual == expected, "got %s" % actual)
    if sent:
        cross = dict(sent[0][1], serviceId=SVC_B, userId=b_same["userId"], externalApplicationId="pa-cross-" + RUN)
        cross_status, cross_code, _ = call("POST", "/policy-applications", KEY_B, cross)
        check("T10", "B cannot attach an application to A's decision -> 404", cross_status == 404, "%s %s" % (cross_status, cross_code))
    _, _, list_b = call("GET", "/users?size=100", KEY_B)
    ids_b = {row["userId"] for row in (list_b or {}).get("content", [])}
    check("T10", "B's own user list contains none of A's users", not (ids_b & ids_a) and len(ids_b) == 3, "%d users" % len(ids_b))
    _, _, foreign_attempts = call("GET", "/events/booking-attempts?userId=" + a_id, KEY_B)
    check("T10", "B's booking-attempt query returns nothing for A's user", (foreign_attempts or {}).get("bookingAttemptCount") == 0,
          str((foreign_attempts or {}).get("bookingAttemptCount")))
    _, _, b_now = call("GET", "/users/" + b_same["userId"], KEY_B)
    b_now = b_now or {}
    _, _, a_now = call("GET", "/users/" + a_id, KEY_A)
    a_now = a_now or {}
    check("T10", "A's policy decision is not visible on B's user with the same externalUserId",
          a_now.get("latestAction") == action and b_now.get("latestAction") is None,
          "A: credit=%s score=%s latestAction=%s | B: credit=%s score=%s latestAction=%s" % (
              a_now.get("creditScore"), a_now.get("anomalyScore"), a_now.get("latestAction"),
              b_now.get("creditScore"), b_now.get("anomalyScore"), b_now.get("latestAction")))

    failed = [row for row in results if not row[2]]
    print("\n%d checks, %d passed, %d failed" % (len(results), len(results) - len(failed), len(failed)))
    for test_id, name, _, detail in failed:
        print("  FAILED %s %s %s" % (test_id, name, detail))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
