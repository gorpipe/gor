package org.gorpipe.gornew.script;

public record Statement(String name, String body) {
    public static Statement create(String name, String body) {
        return new Statement(name, body);
    }

    public static Statement main(String body) {
        return new Statement(null, body);
    }

    public boolean isCreate() {
        return name != null;
    }
}
