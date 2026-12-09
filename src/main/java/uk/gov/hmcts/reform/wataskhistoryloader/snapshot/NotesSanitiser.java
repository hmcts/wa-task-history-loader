package uk.gov.hmcts.reform.wataskhistoryloader.snapshot;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Takes the repeats out of the notes of the tasks in the snapshot.
 *
 * <p>Task Management adds every warning it is sent to a task's notes and never looks at the ones the task
 * already has. A task that is sent the same warning again and again ends up with thousands of copies of one
 * note. The plan writes a task's notes into its history rows, so those copies made APPLY slow and its JSON too
 * big for the database to take. Here they are removed once, in the work database, and every later step works
 * from notes that hold each note once.
 */
@Component
@Slf4j
class NotesSanitiser {

    /**
     * Notes are the same when they are the same JSON value, whatever order their fields are written in. The
     * first of each stays, in its place. A row whose notes do not repeat is not written, and neither is one
     * that has no list of notes: the path finds nothing to compare there.
     */
    private static final String REMOVE_REPEATS = """
        update primary_task
        set data = jsonb_set(data, '{notes}', (
              select jsonb_agg(note order by place)
              from (select note, min(place) as place
                    from jsonb_path_query(data, '$.notes[*]') with ordinality as listed(note, place)
                    group by note) first_of_each))
        where (select count(*) > count(distinct note)
               from jsonb_path_query(data, '$.notes[*]') as listed(note))""";

    private final NamedParameterJdbcTemplate workJdbc;

    NotesSanitiser(@Qualifier("workJdbc") NamedParameterJdbcTemplate workJdbc) {
        this.workJdbc = workJdbc;
    }

    /**
     * Part of the caller's work transaction, so the snapshot is never seen with the repeats still in it.
     */
    void removeRepeats() {
        int tasks = workJdbc.update(REMOVE_REPEATS, Map.of());
        log.info("Removed repeated notes from {} task rows", tasks);
    }
}
