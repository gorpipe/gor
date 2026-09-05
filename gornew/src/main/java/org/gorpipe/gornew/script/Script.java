package org.gorpipe.gornew.script;

import java.util.List;

public record Script(List<Statement> statements) {

    public Script {
        statements = List.copyOf(statements);
        if (statements.isEmpty()) throw new IllegalArgumentException("Empty script");
        if (statements.get(statements.size() - 1).isCreate()) {
            throw new IllegalArgumentException("Script must end with a main query, not a CREATE");
        }
    }

    public Statement main() {
        return statements.get(statements.size() - 1);
    }

    public List<Statement> creates() {
        return statements.subList(0, statements.size() - 1);
    }
}
