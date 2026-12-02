package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.DataType;

/**
 * A column of a step's header: its name, its type, and whether that type is known or assumed.
 *
 * A type is declared when the source stated it — an Arrow file, a {@code ##types} line — or when
 * a step computed the value and so knows what it made. It is assumed when it is only a default: a
 * plain text file's columns read as STRING whether they hold names or numbers. The difference
 * decides whether something that needs the real type can take this one, or has to find out.
 */
public record FlowColumn(String name, DataType type, boolean declared) {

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
