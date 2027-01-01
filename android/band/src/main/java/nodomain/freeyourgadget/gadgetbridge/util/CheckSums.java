/*  Copyright (C) 2015-2025 Andreas Shimokawa, Carsten Pfeiffer, Damien
    Gaignon, Daniele Gobbetti, José Rebelo, Petr Vaněk, vappster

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
// 本文件摘自 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge）的 app/src/main/java/nodomain/freeyourgadget/gadgetbridge/util/CheckSums.java，标签 2026.11.1。
// 由獭獭 App 于 2026-12-26 修改：
// 只搬了两个 getCRC32，原样保留；其余没有搬；类改成不可实例化的工具类。
// 上面列出的改动之外，保留下来的内容都是上游原文。
package nodomain.freeyourgadget.gadgetbridge.util;

import java.util.zip.CRC32;

/** 校验和里的两个 CRC32 函数。 */
public final class CheckSums {
    private CheckSums() {
    }

    public static int getCRC32(byte[] seq) {
        CRC32 crc = new CRC32();
        crc.update(seq);
        return (int) (crc.getValue());
    }

    public static int getCRC32(byte[] seq, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(seq, offset, length);
        return (int) (crc.getValue());
    }
}
