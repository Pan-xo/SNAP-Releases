"use strict";

// Server-only logic. Never return points, thresholds, or weight to clients.
// Do not import this file into the Android package.
const BASE_TRUST_THRESHOLD = 12;
const VERIFIED_MAL_THRESHOLD = 8;
const TRUSTED_VOTE_WEIGHT = 2;
const MAX_POINTS = 50;
const MIN_POINTS = -30;

function votingWeight(points, malVerified) {
    const threshold = malVerified ? VERIFIED_MAL_THRESHOLD : BASE_TRUST_THRESHOLD;
    return Number.isInteger(points) && points >= threshold ? TRUSTED_VOTE_WEIGHT : 1;
}

function evaluateAdjudicatedVote(state, correct, nowMillis) {
    const points = Math.max(MIN_POINTS, Math.min(MAX_POINTS, Number(state.points) || 0));
    const wrong = Math.max(0, Math.floor(Number(state.wrongDecisions) || 0));
    const oldBan = Math.max(0, Number(state.blockedUntilMs) || 0);
    if (correct) {
        return {
            points: Math.min(MAX_POINTS, points + 2),
            wrongDecisions: Math.max(0, wrong - 1),
            blockedUntilMs: oldBan,
        };
    }
    const strikes = wrong + 1;
    const banDays = strikes >= 10 ? 30 : strikes >= 5 ? 7 : 0;
    const newBan = banDays === 0 ? oldBan : nowMillis + banDays * 86_400_000;
    return {
        points: Math.max(MIN_POINTS, points - 3),
        wrongDecisions: strikes,
        blockedUntilMs: Math.max(oldBan, newBan),
    };
}

function isBlocked(state, nowMillis) {
    return Number(state.blockedUntilMs) > nowMillis;
}

function matchesDecision(vote, approved) {
    if (vote !== "up" && vote !== "down") {
        throw new Error("Invalid vote");
    }
    return approved ? vote === "up" : vote === "down";
}

module.exports = {
    votingWeight,
    evaluateAdjudicatedVote,
    isBlocked,
    matchesDecision,
};
