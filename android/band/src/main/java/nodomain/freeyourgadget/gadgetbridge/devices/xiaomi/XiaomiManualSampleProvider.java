/*  Copyright (C) 2024 José Rebelo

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
// 本文件摘自 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge）的 app/src/main/java/nodomain/freeyourgadget/gadgetbridge/devices/xiaomi/XiaomiManualSampleProvider.java，标签 2026.11.1。
// 由獭獭 App 于 2026-12-26 修改：
// 只保留四个类型常量，原样保留；读写数据库的部分没有搬；类改成不可实例化的工具类。
// 上面列出的改动之外，保留下来的内容都是上游原文。
package nodomain.freeyourgadget.gadgetbridge.devices.xiaomi;

/** 手动测量的类型常量。 */
public final class XiaomiManualSampleProvider {
    public static final int TYPE_HR = 0x11;
    public static final int TYPE_SPO2 = 0x12;
    public static final int TYPE_STRESS = 0x13;
    public static final int TYPE_TEMPERATURE = 0x44;

    private XiaomiManualSampleProvider() {
    }
}
