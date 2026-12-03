package org.gorpipe.gor.driver.meta;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.gorpipe.gor.model.ChromoLookup;
import org.gorpipe.gor.session.GorSession;

/**
 * Reference to a dictionary table source (.gord), with the query options the table applies to its entries.
 *
 * <p>The session is carried so the entries are opened through the query's (secure) file reader.  It is not part of
 * the reference's identity and is never serialized.
 */
public class DictionarySourceReference extends SourceReference {

    private final TableQuery query;

    @JsonIgnore
    private final transient GorSession session;

    public DictionarySourceReference(String url, String securityContext, String commonRoot, long queryTime,
                                     ChromoLookup lookup, TableQuery query, GorSession session) {
        super(url, securityContext, commonRoot, queryTime, lookup, null, false, true);
        this.query = query != null ? query : TableQuery.ALL;
        this.session = session;
    }

    public TableQuery getQuery() {
        return query;
    }

    @JsonIgnore
    public GorSession getSession() {
        return session;
    }

    /**
     * The dictionary reference this reference was resolved from (links are followed with new references whose
     * parent is the original), or null if there is none.
     */
    public static DictionarySourceReference find(SourceReference reference) {
        for (SourceReference r = reference; r != null; r = r.getParentSourceReference()) {
            if (r instanceof DictionarySourceReference d) {
                return d;
            }
        }
        return null;
    }
}
