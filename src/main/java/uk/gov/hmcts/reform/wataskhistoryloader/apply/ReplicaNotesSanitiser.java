package uk.gov.hmcts.reform.wataskhistoryloader.apply;

/**
 * Takes the repeats out of the notes of the rows a trial copies from the replica, as the snapshot step does for
 * the rows it reads from the primary.
 *
 * <p>The replica's history keeps a full copy of a task's notes in every row, and for some tasks those notes are
 * one warning repeated thousands of times: hundreds of megabytes for one task, more than the copy can carry and
 * slow to bring over. The replica is only read, so nothing can be put right there. This is SQL for the
 * replica's own read instead: each row loses its repeats before it is sent, and they never travel.
 */
final class ReplicaNotesSanitiser {

    /**
     * Notes are the same when they are the same JSON value, whatever order their fields are written in. The
     * first of each stays, in its place. A row without a list of notes comes back as it is. The row is named
     * once, in FROM, so it is made JSON once however often the expression then uses it.
     */
    private static final String WITHOUT_REPEATS = """
        (select case when jsonb_typeof(doc -> 'notes') = 'array'
                     then jsonb_set(doc, '{notes}', (
                            select coalesce(jsonb_agg(note order by place), '[]')
                            from (select note, min(place) as place
                                  from jsonb_array_elements(doc -> 'notes') with ordinality as listed(note, place)
                                  group by note) first_of_each))
                     else doc end
         from %s as copied(doc))""";

    private ReplicaNotesSanitiser() {
    }

    /**
     * SQL for the given row with each of its notes in it once.
     *
     * @param row SQL for a row as a jsonb document, such as {@code to_jsonb(r)}
     */
    static String withoutRepeats(String row) {
        return WITHOUT_REPEATS.formatted(row);
    }
}
