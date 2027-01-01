// 这是獭獭 App 自己写的最小实现，不是 slf4j 的代码：搬来的 Gadgetbridge 解析器按 org.slf4j.Logger 的方法签名打日志，
// 这里提供同名同参数的接口让它们能编译。没有复制 slf4j 的任何源文件。由獭獭 App 于 2026-12-26 编写。
package org.slf4j;

/**
 * 日志接口，方法签名与 slf4j 1.x 的同名接口一致。占位符是成对的花括号，按顺序填入参数；
 * 最后一个参数如果是异常，会把它的堆栈接在消息后面。
 */
public interface Logger {
    boolean isDebugEnabled();

    void debug(String msg);

    void debug(String format, Object arg);

    void debug(String format, Object arg1, Object arg2);

    void debug(String format, Object... arguments);

    void info(String msg);

    void info(String format, Object arg);

    void info(String format, Object arg1, Object arg2);

    void info(String format, Object... arguments);

    void warn(String msg);

    void warn(String format, Object arg);

    void warn(String format, Object arg1, Object arg2);

    void warn(String format, Object... arguments);

    void error(String msg);

    void error(String format, Object arg);

    void error(String format, Object arg1, Object arg2);

    void error(String format, Object... arguments);
}
