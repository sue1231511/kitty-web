/*  Copyright (C) 2015-2024 Andreas Shimokawa, AndrewH, Carsten Pfeiffer,
    Daniele Gobbetti, José Rebelo, Pavel Elagin, Petr Vaněk

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
// 本文件摘自 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge）的 app/src/main/java/nodomain/freeyourgadget/gadgetbridge/util/DateTimeUtils.java，标签 2026.11.1。
// 由獭獭 App 于 2026-12-26 修改：
// 只搬了 formatIso8601(Date)，并去掉了针对旧系统的分支（这里最低系统版本更高，用不到）；
// 其余没有搬；类改成不可实例化的工具类。
// 上面列出的改动之外，保留下来的内容都是上游原文。
package nodomain.freeyourgadget.gadgetbridge.util;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 时间格式化，只有解析器打印日志用到的一个函数。 */
public final class DateTimeUtils {
    private DateTimeUtils() {
    }

    public static String formatIso8601(Date date) {
        // 上游先判断系统版本：7 及以上走这一行，更旧的系统走另一个格式；这里的最低版本已经高于分界，只剩这一个分支
            return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(date);
    }
}
