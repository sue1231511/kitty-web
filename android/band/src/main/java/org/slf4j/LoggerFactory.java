// 这是獭獭 App 自己写的最小实现，不是 slf4j 的代码，没有复制 slf4j 的任何源文件。由獭獭 App 于 2026-12-26 编写。
package org.slf4j;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Arrays;

/**
 * 日志工厂。默认不输出任何东西；要输出时用 {@link #setSink} 设一个出口。
 *
 * <p>调试级别的日志默认丢弃，即使设了出口也不输出：搬来的解析器会在这一级打印每一条健康数据，
 * 这些不应该进系统日志。信息级别只有同步流程的诊断日志在用（清单里有哪几种文件、每个文件取回来解没解开），
 * 不带测量值，会送到出口；警告和错误也一样。
 */
public final class LoggerFactory {
    /** 与 android.util.Log 的级别常量相同：3 调试、4 信息、5 警告、6 错误。 */
    public interface Sink {
        void log(int priority, String tag, String message);
    }

    private static volatile Sink sink = null;

    private LoggerFactory() {
    }

    /** 设置日志出口，传 null 表示不输出。 */
    public static void setSink(final Sink sink) {
        LoggerFactory.sink = sink;
    }

    public static Logger getLogger(final Class<?> clazz) {
        return new Impl(clazz);
    }

    public static Logger getLogger(final String name) {
        return new Impl(name);
    }

    private static final class Impl implements Logger {
        private static final int DEBUG = 3;
        private static final int INFO = 4;
        private static final int WARN = 5;
        private static final int ERROR = 6;
        /** Android 系统日志的标签最长 23 个字符，超出的部分会被截掉。 */
        private static final int MAX_TAG = 23;

        private final String name;

        Impl(final Class<?> clazz) {
            this(clazz.getSimpleName());
        }

        Impl(final String name) {
            this.name = name;
        }

        @Override
        public boolean isDebugEnabled() {
            return false;
        }

        @Override
        public void debug(final String msg) {
            log(DEBUG, msg, null);
        }

        @Override
        public void debug(final String format, final Object arg) {
            log(DEBUG, format, new Object[]{arg});
        }

        @Override
        public void debug(final String format, final Object arg1, final Object arg2) {
            log(DEBUG, format, new Object[]{arg1, arg2});
        }

        @Override
        public void debug(final String format, final Object... arguments) {
            log(DEBUG, format, arguments);
        }

        @Override
        public void info(final String msg) {
            log(INFO, msg, null);
        }

        @Override
        public void info(final String format, final Object arg) {
            log(INFO, format, new Object[]{arg});
        }

        @Override
        public void info(final String format, final Object arg1, final Object arg2) {
            log(INFO, format, new Object[]{arg1, arg2});
        }

        @Override
        public void info(final String format, final Object... arguments) {
            log(INFO, format, arguments);
        }

        @Override
        public void warn(final String msg) {
            log(WARN, msg, null);
        }

        @Override
        public void warn(final String format, final Object arg) {
            log(WARN, format, new Object[]{arg});
        }

        @Override
        public void warn(final String format, final Object arg1, final Object arg2) {
            log(WARN, format, new Object[]{arg1, arg2});
        }

        @Override
        public void warn(final String format, final Object... arguments) {
            log(WARN, format, arguments);
        }

        @Override
        public void error(final String msg) {
            log(ERROR, msg, null);
        }

        @Override
        public void error(final String format, final Object arg) {
            log(ERROR, format, new Object[]{arg});
        }

        @Override
        public void error(final String format, final Object arg1, final Object arg2) {
            log(ERROR, format, new Object[]{arg1, arg2});
        }

        @Override
        public void error(final String format, final Object... arguments) {
            log(ERROR, format, arguments);
        }

        private void log(final int priority, final String format, final Object[] arguments) {
            final Sink sink = LoggerFactory.sink;
            if (sink == null || priority < INFO) {
                return;
            }

            Object[] args = arguments == null ? new Object[0] : arguments;
            String message = format;
            if (args.length > 0 && args[args.length - 1] instanceof Throwable) {
                final Throwable throwable = (Throwable) args[args.length - 1];
                args = Arrays.copyOf(args, args.length - 1);
                message = format(format, args) + "\n" + stackTrace(throwable);
            } else {
                message = format(format, args);
            }
            sink.log(priority, name.length() > MAX_TAG ? name.substring(0, MAX_TAG) : name, message);
        }

        /** 按顺序把成对的花括号换成参数；参数不够时剩下的花括号原样保留。 */
        static String format(final String format, final Object[] args) {
            int arg = 0;
            int from = 0;
            final StringBuilder out = new StringBuilder();
            while (arg < args.length) {
                final int at = format.indexOf("{}", from);
                if (at < 0) {
                    break;
                }
                out.append(format, from, at).append(String.valueOf(args[arg++]));
                from = at + 2;
            }
            return out.append(format, from, format.length()).toString();
        }

        private static String stackTrace(final Throwable throwable) {
            final StringWriter text = new StringWriter();
            throwable.printStackTrace(new PrintWriter(text));
            return text.toString();
        }
    }
}
