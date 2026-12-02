package com.shoppilot.backend.persistence;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 仅归一化当前迁移用到的表达式，保留运算优先级、参数顺序和值。 */
final class SchemaExpression {
    private static final Pattern TOKEN = Pattern.compile(
            "(?:(?i:_(?:utf8mb4|utf8mb3|utf8|ascii|binary))\\s*)?(?<quote>\\\\'|')"
                    + "|`[\\w]+`|[\\w]+|<=>|>=|<=|<>|!=|[(),=<>+\\-]");
    private final List<String> tokens;
    private int cursor;

    private SchemaExpression(String sql) {
        tokens = tokens(sql);
    }

    static List<String> tokens(String sql) {
        var result = new ArrayList<String>();
        var matcher = TOKEN.matcher(sql);
        int end = 0;
        while (end < sql.length() && matcher.region(end, sql.length()).find()) {
            if (!sql.substring(end, matcher.start()).isBlank()) {
                throw invalidExpression(sql);
            }
            String quote = matcher.group("quote");
            if (quote == null) {
                result.add(matcher.group().replace("`", "").toLowerCase(Locale.ROOT));
                end = matcher.end();
            } else {
                var literal = readLiteral(sql, matcher.end(), quote);
                result.add(literal.token());
                end = literal.end();
            }
        }
        if (!sql.substring(end).isBlank()) {
            throw invalidExpression(sql);
        }
        return result;
    }

    private record Literal(String token, int end) { }

    private static Literal readLiteral(String sql, int index, String quote) {
        // CHECK_CLAUSE 可能多转义一层引号和反斜杠。只在当前字面量内解释这层编码。
        boolean metadata = quote.equals("\\'");
        String backslash = metadata ? "\\\\" : "\\";
        var value = new StringBuilder();
        while (index < sql.length()) {
            if (sql.startsWith(quote, index)) {
                index += quote.length();
                if (!sql.startsWith(quote, index)) {
                    String token = "'" + value.toString().replace("\\", "\\\\").replace("'", "''") + "'";
                    return new Literal(token, index);
                }
                value.append('\'');
                index += quote.length();
            } else if (sql.startsWith(backslash, index)) {
                index += backslash.length();
                if (index == sql.length()) {
                    break;
                }
                if (sql.startsWith(quote, index)) {
                    value.append('\'');
                    index += quote.length();
                } else if (sql.startsWith(backslash, index)) {
                    value.append('\\');
                    index += backslash.length();
                } else {
                    appendSqlEscape(value, unescapedCharacter(sql, index++, metadata));
                }
            } else {
                value.append(unescapedCharacter(sql, index++, metadata));
            }
        }
        throw invalidExpression(sql);
    }

    private static char unescapedCharacter(String sql, int index, boolean metadata) {
        char value = sql.charAt(index);
        if (metadata && (value == '\'' || value == '\\')) {
            throw invalidExpression(sql);
        }
        return value;
    }

    private static void appendSqlEscape(StringBuilder value, char escaped) {
        // 本解析器不支持 LIKE。MySQL 在普通字符串值中保留这两个反斜杠。
        if (escaped == '%' || escaped == '_') {
            value.append('\\');
        }
        value.append(switch (escaped) {
            case '0' -> '\0';
            case 'b' -> '\b';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'Z' -> '\u001a';
            default -> escaped;
        });
    }

    private static IllegalArgumentException invalidExpression(String sql) {
        return new IllegalArgumentException("无法归一化 SQL 表达式：" + sql);
    }

    static Object canonical(String sql) {
        var parser = new SchemaExpression(sql);
        var expression = parser.expression(1);
        if (parser.cursor != parser.tokens.size()) {
            throw new IllegalArgumentException("表达式未完整解析：" + sql);
        }
        return expression;
    }

    private Object expression(int minimum) {
        Object left = atom();
        while (precedence(peek()) >= minimum) {
            String op = take();
            int precedence = precedence(op);
            left = switch (op) {
                case "between" -> {
                    Object lower = expression(precedence + 1);
                    require("and");
                    yield List.of(op, left, lower, expression(precedence + 1));
                }
                case "is" -> {
                    boolean negated = accept("not");
                    require("null");
                    yield List.of(negated ? "is not null" : "is null", left);
                }
                case "in" -> {
                    require("(");
                    yield List.of(op, left, arguments());
                }
                default -> binary(op, left, expression(precedence + 1));
            };
        }
        return left;
    }

    private Object atom() {
        String token = take();
        return switch (token) {
            case "(" -> {
                Object nested = expression(1);
                require(")");
                yield nested;
            }
            case "not" -> List.of(token, expression(3));
            case "case" -> {
                require("when");
                Object condition = expression(1);
                require("then");
                Object yes = expression(1);
                require("else");
                Object no = expression(1);
                require("end");
                yield List.of(token, condition, yes, no);
            }
            case "cast" -> {
                require("(");
                Object value = expression(1);
                require("as");
                require("char");
                if (accept("character")) {
                    require("set");
                } else {
                    require("charset");
                }
                String charset = take();
                require(")");
                yield List.of(token, value, charset);
            }
            default -> {
                if (!accept("(")) {
                    yield token;
                }
                var args = arguments();
                // MySQL 用 LENGTH 输出 OCTET_LENGTH，两者都计算字节长度。
                if (token.equals("length") || token.equals("octet_length")) {
                    if (args.size() != 1) {
                        throw new IllegalArgumentException("字节长度函数必须有一个参数：" + token);
                    }
                    yield List.of("call", "length", args);
                }
                yield List.of("call", token, args);
            }
        };
    }

    private List<Object> arguments() {
        var values = new ArrayList<>();
        do {
            values.add(expression(1));
        } while (accept(","));
        require(")");
        return values;
    }

    private static Object binary(String op, Object left, Object right) {
        if (op.equals("and") || op.equals("or")) {
            var operands = new ArrayList<>();
            operands.add(op);
            appendOperands(operands, op, left);
            appendOperands(operands, op, right);
            return operands;
        }
        return List.of(op.equals("!=") ? "<>" : op, left, right);
    }

    private static void appendOperands(List<Object> target, String op, Object value) {
        if (value instanceof List<?> list && op.equals(list.get(0))) {
            target.addAll(list.subList(1, list.size()));
        } else {
            target.add(value);
        }
    }

    private static int precedence(String token) {
        return switch (token) {
            case "or" -> 1;
            case "and" -> 2;
            case "between" -> 3;
            case "in", "is", "=", "<>", "!=", "<=>", ">", "<", ">=", "<=" -> 4;
            case "+", "-" -> 5;
            default -> 0;
        };
    }

    private String peek() {
        return cursor == tokens.size() ? "" : tokens.get(cursor);
    }

    private String take() {
        if (cursor == tokens.size()) {
            throw new IllegalArgumentException("SQL 表达式意外结束");
        }
        return tokens.get(cursor++);
    }

    private boolean accept(String token) {
        if (!peek().equals(token)) {
            return false;
        }
        cursor++;
        return true;
    }

    private void require(String token) {
        if (!accept(token)) {
            throw new IllegalArgumentException("SQL 表达式预期 " + token + "，实际 " + peek());
        }
    }
}
