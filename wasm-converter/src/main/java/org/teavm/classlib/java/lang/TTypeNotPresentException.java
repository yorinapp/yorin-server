package org.teavm.classlib.java.lang;

public class TTypeNotPresentException extends RuntimeException {
    private final String typeName;

    public TTypeNotPresentException(String typeName, Throwable cause) {
        super("Type " + typeName + " not present", cause);
        this.typeName = typeName;
    }

    public String typeName() {
        return typeName;
    }
}
