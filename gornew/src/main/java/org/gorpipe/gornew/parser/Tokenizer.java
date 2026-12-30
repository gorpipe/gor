package org.gorpipe.gornew.parser;

import java.util.ArrayList;
import java.util.List;

public final class Tokenizer {

    public enum Type {
        IDENT, STRING, NUMBER, EQ, NE, LT, LE, GT, GE, LPAREN, RPAREN, COMMA, EOF, AND, OR,
        PLUS, MINUS, STAR, SLASH, PERCENT, TILDE
    }

    public record Token(Type type, String text, int pos) {}

    private final String src;
    private int i;
    private final List<Token> out = new ArrayList<>();

    private Tokenizer(String src) {
        this.src = src;
    }

    public static List<Token> tokenize(String src) {
        Tokenizer t = new Tokenizer(src);
        t.run();
        return t.out;
    }

    private void run() {
        while (i < src.length()) {
            char c = src.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            int start = i;
            if (c == '\'') {
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < src.length() && src.charAt(i) != '\'') {
                    sb.append(src.charAt(i));
                    i++;
                }
                if (i >= src.length()) throw new IllegalArgumentException("Unterminated string at " + start);
                i++;
                out.add(new Token(Type.STRING, sb.toString(), start));
            } else if (c == '(') {
                out.add(new Token(Type.LPAREN, "(", start));
                i++;
            } else if (c == ')') {
                out.add(new Token(Type.RPAREN, ")", start));
                i++;
            } else if (c == ',') {
                out.add(new Token(Type.COMMA, ",", start));
                i++;
            } else if (c == '=') {
                out.add(new Token(Type.EQ, "=", start));
                i++;
            } else if (c == '!' && i + 1 < src.length() && src.charAt(i + 1) == '=') {
                out.add(new Token(Type.NE, "!=", start));
                i += 2;
            } else if (c == '<') {
                if (i + 1 < src.length() && src.charAt(i + 1) == '=') {
                    out.add(new Token(Type.LE, "<=", start));
                    i += 2;
                } else {
                    out.add(new Token(Type.LT, "<", start));
                    i++;
                }
            } else if (c == '>') {
                if (i + 1 < src.length() && src.charAt(i + 1) == '=') {
                    out.add(new Token(Type.GE, ">=", start));
                    i += 2;
                } else {
                    out.add(new Token(Type.GT, ">", start));
                    i++;
                }
            } else if (Character.isDigit(c)) {
                while (i < src.length() && (Character.isDigit(src.charAt(i)) || src.charAt(i) == '.')) i++;
                // An exponent, as in 1e-10 or 2.5E3: only when digits follow, so 2e alone is not one.
                if (i < src.length() && (src.charAt(i) == 'e' || src.charAt(i) == 'E')) {
                    int j = i + 1;
                    if (j < src.length() && (src.charAt(j) == '+' || src.charAt(j) == '-')) j++;
                    if (j < src.length() && Character.isDigit(src.charAt(j))) {
                        while (j < src.length() && Character.isDigit(src.charAt(j))) j++;
                        i = j;
                    }
                }
                out.add(new Token(Type.NUMBER, src.substring(start, i), start));
            } else if (c == '+') {
                out.add(new Token(Type.PLUS, "+", start));
                i++;
            } else if (c == '-') {
                out.add(new Token(Type.MINUS, "-", start));
                i++;
            } else if (c == '*') {
                out.add(new Token(Type.STAR, "*", start));
                i++;
            } else if (c == '/') {
                out.add(new Token(Type.SLASH, "/", start));
                i++;
            } else if (c == '~') {
                out.add(new Token(Type.TILDE, "~", start));
                i++;
            } else if (c == '%') {
                out.add(new Token(Type.PERCENT, "%", start));
                i++;
            } else if (isIdentStart(c)) {
                while (i < src.length() && isIdentPart(src.charAt(i))) i++;
                String text = src.substring(start, i);
                String lower = text.toLowerCase();
                if (lower.equals("and")) out.add(new Token(Type.AND, text, start));
                else if (lower.equals("or")) out.add(new Token(Type.OR, text, start));
                else out.add(new Token(Type.IDENT, text, start));
            } else {
                throw new IllegalArgumentException("Unexpected character '" + c + "' at " + start);
            }
        }
        out.add(new Token(Type.EOF, "", src.length()));
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}
