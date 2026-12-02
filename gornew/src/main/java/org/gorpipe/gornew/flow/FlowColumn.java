package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.DataType;

/**
 * A column of a step's header: its identity, its name, its type, and whether that type is known
 * or assumed.
 *
 * The id says which column this is, whatever it is called. A column handed on unchanged keeps the
 * id it had, through a RENAME as through a WHERE; a column a step makes, or one it cannot vouch
 * for, gets a new one. So a column read late in a query is traced to the source column it came
 * from by its id, without following names that may have changed or that two columns may share.
 * Ids are numbered in the order the analysis meets the columns, sources first, so the same plan
 * always gets the same ids.
 *
 * A type is declared when the source stated it — an Arrow file, a {@code ##types} line — or when
 * a step computed the value and so knows what it made. It is assumed when it is only a default: a
 * plain text file's columns read as STRING whether they hold names or numbers. The difference
 * decides whether something that needs the real type can take this one, or has to find out.
 */
public record FlowColumn(int id, String name, DataType type, boolean declared) {

    /** The type as old gorpipe writes it in a header, in brackets when only assumed. */
    @Override
    public String toString() {
        String code = switch (type) {
            case INT -> "I";
            case LONG -> "L";
            case DOUBLE -> "D";
            case BOOLEAN -> "B";
            case STRING -> "S";
        };
        return name + ":" + (declared ? code : "(" + code + ")");
    }
}
