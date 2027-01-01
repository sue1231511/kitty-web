// 獭獭 App 于 2026-12-26 手写的数据类，对应 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge，
// 标签 2026.11.1）里由 greenDAO 在构建时生成的 entities/HeartPulseSample；上游源码树里没有那个文件，所以这里没有它的版权头。
// 字段和访问方法的名字照搬解析器用到的那些，搬来的解析器可以原样使用。
package nodomain.freeyourgadget.gadgetbridge.entities;

/** 一次心跳，只有时间。 */
public class HeartPulseSample {
    /** 毫秒。 */
    private long timestamp;

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(final long timestamp) {
        this.timestamp = timestamp;
    }
}
