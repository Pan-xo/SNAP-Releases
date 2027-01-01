/**
 * SNAP community schema for PocketBase 0.23+.
 *
 * Security posture: public read access only for moderator-approved mappings.
 * All writes are superuser-only until authenticated submission endpoints,
 * rate limits, vote aggregation, and abuse controls are implemented.
 *
 * Apply in a disposable local PocketBase instance before deploying.
 */
migrate(
    (app) => {
        const contributors = new Collection({
            type: "auth",
            name: "contributors",
            listRule: "id = @request.auth.id",
            viewRule: "id = @request.auth.id",
            createRule: null,
            updateRule: null,
            deleteRule: null,
            fields: [
                {
                    name: "nickname",
                    type: "text",
                    required: false,
                    max: 48,
                },
            ],
        });
        app.save(contributors);

        const suggestions = new Collection({
            type: "base",
            name: "release_suggestions",
            listRule: "status = 'approved'",
            viewRule: "status = 'approved'",
            createRule: null,
            updateRule: null,
            deleteRule: null,
            fields: [
                { name: "mal_anime_id", type: "number", required: true, onlyInt: true, min: 1 },
                { name: "episode_number", type: "number", required: true, onlyInt: true, min: 1 },
                {
                    name: "torrent_hash",
                    type: "text",
                    required: true,
                    min: 40,
                    max: 40,
                    pattern: "^[0-9a-fA-F]{40}$",
                },
                { name: "file_index", type: "number", onlyInt: true, min: 0 },
                { name: "file_name", type: "text", required: true, max: 300 },
                { name: "duration_ms", type: "number", onlyInt: true, min: 0 },
                { name: "release_title", type: "text", required: false, max: 300 },
                {
                    name: "submitted_by",
                    type: "relation",
                    collectionId: contributors.id,
                    maxSelect: 1,
                    cascadeDelete: false,
                },
                {
                    name: "status",
                    type: "select",
                    required: true,
                    maxSelect: 1,
                    values: ["pending", "approved", "rejected"],
                },
                { name: "upvote_count", type: "number", onlyInt: true, min: 0 },
                { name: "downvote_count", type: "number", onlyInt: true, min: 0 },
                { name: "report_count", type: "number", onlyInt: true, min: 0 },
            ],
            indexes: [
                "CREATE UNIQUE INDEX idx_snap_suggestion_identity ON release_suggestions (mal_anime_id, episode_number, torrent_hash, file_index)",
                "CREATE INDEX idx_snap_suggestion_lookup ON release_suggestions (status, mal_anime_id, episode_number)",
            ],
        });
        app.save(suggestions);

        const votes = new Collection({
            type: "base",
            name: "release_votes",
            listRule: null,
            viewRule: null,
            createRule: null,
            updateRule: null,
            deleteRule: null,
            fields: [
                {
                    name: "suggestion",
                    type: "relation",
                    required: true,
                    collectionId: suggestions.id,
                    maxSelect: 1,
                    cascadeDelete: true,
                },
                {
                    name: "contributor",
                    type: "relation",
                    required: true,
                    collectionId: contributors.id,
                    maxSelect: 1,
                    cascadeDelete: true,
                },
                {
                    name: "vote",
                    type: "select",
                    required: true,
                    maxSelect: 1,
                    values: ["up", "down"],
                },
            ],
            indexes: [
                "CREATE UNIQUE INDEX idx_snap_vote_once ON release_votes (suggestion, contributor)",
            ],
        });
        app.save(votes);

        const reports = new Collection({
            type: "base",
            name: "release_reports",
            listRule: null,
            viewRule: null,
            createRule: null,
            updateRule: null,
            deleteRule: null,
            fields: [
                {
                    name: "suggestion",
                    type: "relation",
                    required: true,
                    collectionId: suggestions.id,
                    maxSelect: 1,
                    cascadeDelete: true,
                },
                {
                    name: "contributor",
                    type: "relation",
                    required: true,
                    collectionId: contributors.id,
                    maxSelect: 1,
                    cascadeDelete: true,
                },
                {
                    name: "reason",
                    type: "select",
                    required: true,
                    maxSelect: 1,
                    values: [
                        "wrong_anime_or_episode",
                        "mismatched_duration",
                        "bad_audio_or_subtitles",
                        "unsafe_file",
                        "other",
                    ],
                },
                { name: "details", type: "text", required: false, max: 500 },
            ],
            indexes: [
                "CREATE UNIQUE INDEX idx_snap_report_once ON release_reports (suggestion, contributor)",
            ],
        });
        app.save(reports);
    },
    (app) => {
        app.delete(app.findCollectionByNameOrId("release_reports"));
        app.delete(app.findCollectionByNameOrId("release_votes"));
        app.delete(app.findCollectionByNameOrId("release_suggestions"));
        app.delete(app.findCollectionByNameOrId("contributors"));
    },
);
