/**
 * Extend the approval-first schema with private, server-managed trust state.
 * Scores and linked MAL identifiers never appear in public collections.
 */
migrate(
    (app) => {
        const contributors = app.findCollectionByNameOrId("contributors");
        const suggestions = app.findCollectionByNameOrId("release_suggestions");
        const votes = app.findCollectionByNameOrId("release_votes");

        const trust = new Collection({
            type: "base",
            name: "contributor_trust",
            listRule: null,
            viewRule: null,
            createRule: null,
            updateRule: null,
            deleteRule: null,
            fields: [
                {
                    type: "relation",
                    name: "contributor",
                    required: true,
                    maxSelect: 1,
                    collectionId: contributors.id,
                    cascadeDelete: true,
                },
                { type: "number", name: "points", onlyInt: true, min: -30, max: 50 },
                { type: "number", name: "wrong_decisions", onlyInt: true, min: 0 },
                { type: "number", name: "blocked_until_ms", onlyInt: true, min: 0 },
                { type: "text", name: "mal_user_id", max: 40 },
                { type: "number", name: "reviewed_vote_count", onlyInt: true, min: 0 },
                { type: "number", name: "last_submission_ms", onlyInt: true, min: 0 },
                { type: "number", name: "last_vote_ms", onlyInt: true, min: 0 },
                { type: "number", name: "last_report_ms", onlyInt: true, min: 0 },
            ],
            indexes: [
                "CREATE UNIQUE INDEX idx_snap_trust_contributor ON contributor_trust (contributor)",
                "CREATE UNIQUE INDEX idx_snap_trust_mal ON contributor_trust (mal_user_id) WHERE mal_user_id != ''",
            ],
        });
        app.save(trust);

        suggestions.fields.add(new NumberField({
            name: "weighted_upvote_count",
            onlyInt: true,
            min: 0,
        }));
        suggestions.fields.add(new NumberField({
            name: "weighted_downvote_count",
            onlyInt: true,
            min: 0,
        }));
        app.save(suggestions);

        votes.fields.add(new NumberField({
            name: "vote_weight",
            onlyInt: true,
            min: 1,
            max: 2,
        }));
        votes.fields.add(new BoolField({ name: "adjudicated" }));
        app.save(votes);
    },
    (app) => {
        const votes = app.findCollectionByNameOrId("release_votes");
        votes.fields.removeByName("vote_weight");
        votes.fields.removeByName("adjudicated");
        app.save(votes);

        const suggestions = app.findCollectionByNameOrId("release_suggestions");
        suggestions.fields.removeByName("weighted_upvote_count");
        suggestions.fields.removeByName("weighted_downvote_count");
        app.save(suggestions);

        app.delete(app.findCollectionByNameOrId("contributor_trust"));
    },
);
