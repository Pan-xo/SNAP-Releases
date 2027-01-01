/*
 * SNAP community write endpoints.
 * Guest mode uses a pseudonymous PocketBase contributor token: no MAL account
 * is required or disclosed. Collection writes remain administrator-only;
 * validated custom routes perform server-owned writes.
 *
 * DEPLOYMENT GATE: configure PocketBase's global rate limiter and an edge
 * per-IP signup throttle before exposing the guest-registration route.
 */

// Issue unprivileged community identity; no email, MAL data or playback history
// is collected from the user's device.
routerAdd("POST", "/api/snap/v1/guest", (e) => {
    const guest = new Record(e.app.findCollectionByNameOrId("contributors"));
    guest.setEmail("guest-" + $security.randomString(24).toLowerCase() + "@snap.invalid");
    guest.setRandomPassword();
    e.app.runInTransaction((tx) => {
        tx.save(guest);
        const state = new Record(tx.findCollectionByNameOrId("contributor_trust"));
        state.set("contributor", guest.id);
        tx.save(state);
    });
    return e.json(201, { token: guest.newAuthToken(), contributorId: guest.id });
}, $apis.requireGuestOnly(), $apis.bodyLimit(1024));

routerAdd("POST", "/api/snap/v1/suggestions", (e) => {
    const data = e.requestInfo().body || {};
    const malAnimeId = Number(data.malAnimeId);
    const episode = Number(data.episodeNumber);
    const fileIndex = Number(data.fileIndex);
    const hash = String(data.infoHash || "").toLowerCase();
    const name = String(data.fileName || "").trim();
    if (!Number.isSafeInteger(malAnimeId) || malAnimeId <= 0 ||
        !Number.isSafeInteger(episode) || episode <= 0 ||
        !Number.isSafeInteger(fileIndex) || fileIndex < 0 ||
        !/^[a-f0-9]{40}$/.test(hash) || name.length < 3 || name.length > 300) {
        throw new BadRequestError("Invalid release mapping");
    }
    const now = Date.now();
    let suggestionId = "";
    e.app.runInTransaction((tx) => {
        const state = tx.findFirstRecordByData("contributor_trust", "contributor", e.auth.id);
        if (now - state.getInt("last_submission_ms") < 120000) {
            throw new TooManyRequestsError("Please wait before suggesting another release");
        }
        const suggestion = new Record(tx.findCollectionByNameOrId("release_suggestions"));
        suggestion.set("mal_anime_id", malAnimeId);
        suggestion.set("episode_number", episode);
        suggestion.set("torrent_hash", hash);
        suggestion.set("file_index", fileIndex);
        suggestion.set("file_name", name);
        suggestion.set("submitted_by", e.auth.id);
        suggestion.set("status", "pending"); // Never trust client-supplied approval status.
        tx.save(suggestion);
        suggestionId = suggestion.id;
        state.set("last_submission_ms", now);
        tx.save(state);
    });
    return e.json(201, { suggestionId, status: "pending" });
}, $apis.requireAuth("contributors"), $apis.bodyLimit(4096));

routerAdd("POST", "/api/snap/v1/suggestions/{id}/vote", (e) => {
    const policy = require(__hooks + "/lib/trust.js");
    const direction = (e.requestInfo().body || {}).vote;
    if (direction !== "up" && direction !== "down") {
        throw new BadRequestError("Vote must be up or down");
    }
    const suggestionId = e.request.pathValue("id");
    const now = Date.now();
    e.app.runInTransaction((tx) => {
        const state = tx.findFirstRecordByData("contributor_trust", "contributor", e.auth.id);
        if (policy.isBlocked({ blockedUntilMs: state.getInt("blocked_until_ms") }, now)) {
            throw new ForbiddenError("Voting is temporarily restricted");
        }
        if (now - state.getInt("last_vote_ms") < 30000) {
            throw new TooManyRequestsError("Please wait before voting again");
        }
        const suggestion = tx.findRecordById("release_suggestions", suggestionId);
        const status = suggestion.getString("status");
        if (status === "rejected") throw new BadRequestError("Cannot vote on rejected mapping");

        const matching = tx.findRecordsByFilter(
            "release_votes", "suggestion = {:id} && contributor = {:who}", "", 1, 0,
            { id: suggestionId, who: e.auth.id },
        );
        const vote = matching.length
            ? matching[0]
            : new Record(tx.findCollectionByNameOrId("release_votes"));
        if (!matching.length) {
            vote.set("suggestion", suggestionId);
            vote.set("contributor", e.auth.id);
            vote.set("vote_weight", policy.votingWeight(
                state.getInt("points"), state.getString("mal_user_id") !== "",
            ));
            // New votes after approval can rank quality, but cannot earn trust.
            vote.set("adjudicated", status !== "pending");
        } else if (vote.getBool("adjudicated")) {
            throw new BadRequestError("Adjudicated votes cannot be changed");
        }
        vote.set("vote", direction);
        tx.save(vote);

        let up = 0, down = 0, weightedUp = 0, weightedDown = 0;
        tx.findAllRecords("release_votes", $dbx.hashExp({ suggestion: suggestionId }))
            .forEach((v) => {
                const weight = Math.max(1, Math.min(2, v.getInt("vote_weight") || 1));
                if (v.getString("vote") === "up") { up++; weightedUp += weight; }
                if (v.getString("vote") === "down") { down++; weightedDown += weight; }
            });
        suggestion.set("upvote_count", up);
        suggestion.set("downvote_count", down);
        suggestion.set("weighted_upvote_count", weightedUp);
        suggestion.set("weighted_downvote_count", weightedDown);
        tx.save(suggestion);
        state.set("last_vote_ms", now);
        tx.save(state);
    });
    return e.json(200, { accepted: true });
}, $apis.requireAuth("contributors"), $apis.bodyLimit(2048));

routerAdd("POST", "/api/snap/v1/suggestions/{id}/report", (e) => {
    const permitted = [
        "wrong_anime_or_episode", "mismatched_duration",
        "bad_audio_or_subtitles", "unsafe_file", "other",
    ];
    const data = e.requestInfo().body || {};
    const reason = String(data.reason || "");
    const details = String(data.details || "").trim();
    if (permitted.indexOf(reason) < 0 || details.length > 500) {
        throw new BadRequestError("Invalid report");
    }
    const suggestionId = e.request.pathValue("id");
    const now = Date.now();
    e.app.runInTransaction((tx) => {
        const state = tx.findFirstRecordByData("contributor_trust", "contributor", e.auth.id);
        if (now - state.getInt("last_report_ms") < 180000) {
            throw new TooManyRequestsError("Please wait before reporting again");
        }
        const suggestion = tx.findRecordById("release_suggestions", suggestionId);
        const report = new Record(tx.findCollectionByNameOrId("release_reports"));
        report.set("suggestion", suggestionId);
        report.set("contributor", e.auth.id);
        report.set("reason", reason);
        report.set("details", details);
        tx.save(report);
        suggestion.set("report_count", suggestion.getInt("report_count") + 1);
        tx.save(suggestion);
        state.set("last_report_ms", now);
        tx.save(state);
    });
    return e.json(201, { accepted: true });
}, $apis.requireAuth("contributors"), $apis.bodyLimit(2048));

// A staff decision is the independent correctness signal; popular opinion is
// not used to reward or penalize voters (which would invite vote brigading).
routerAdd("POST", "/api/snap/v1/moderate/{id}", (e) => {
    const policy = require(__hooks + "/lib/trust.js");
    const status = (e.requestInfo().body || {}).status;
    if (status !== "approved" && status !== "rejected") {
        throw new BadRequestError("Invalid moderation outcome");
    }
    const suggestionId = e.request.pathValue("id");
    let reviewed = 0;
    e.app.runInTransaction((tx) => {
        const suggestion = tx.findRecordById("release_suggestions", suggestionId);
        if (suggestion.getString("status") !== "pending") {
            throw new BadRequestError("Only pending mappings may be resolved");
        }
        tx.findAllRecords("release_votes", $dbx.hashExp({ suggestion: suggestionId }))
            .forEach((vote) => {
                if (vote.getBool("adjudicated")) return;
                const state = tx.findFirstRecordByData(
                    "contributor_trust", "contributor", vote.getString("contributor"),
                );
                const judged = policy.evaluateAdjudicatedVote(
                    {
                        points: state.getInt("points"),
                        wrongDecisions: state.getInt("wrong_decisions"),
                        blockedUntilMs: state.getInt("blocked_until_ms"),
                    },
                    policy.matchesDecision(vote.getString("vote"), status === "approved"),
                    Date.now(),
                );
                state.set("points", judged.points);
                state.set("wrong_decisions", judged.wrongDecisions);
                state.set("blocked_until_ms", judged.blockedUntilMs);
                state.set("reviewed_vote_count", state.getInt("reviewed_vote_count") + 1);
                tx.save(state);
                vote.set("adjudicated", true);
                tx.save(vote);
                reviewed++;
            });
        suggestion.set("status", status);
        tx.save(suggestion);
    });
    return e.json(200, { status, reviewedVotes: reviewed });
}, $apis.requireSuperuserAuth(), $apis.bodyLimit(1024));
