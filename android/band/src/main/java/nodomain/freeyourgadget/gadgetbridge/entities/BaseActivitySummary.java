// 獭獭 App 于 2026-12-26 手写的数据类，对应 Gadgetbridge（https://codeberg.org/Freeyourgadget/Gadgetbridge，
// 标签 2026.11.1）里由 greenDAO 在构建时生成的 entities/BaseActivitySummary；上游源码树里没有那个文件，所以这里没有它的版权头。
// 字段和访问方法的名字照搬解析器用到的那些，搬来的解析器可以原样使用。
package nodomain.freeyourgadget.gadgetbridge.entities;

import java.util.Date;

/** 一次运动的摘要。 */
public class BaseActivitySummary {
    private Long id;
    private Date startTime;
    private Date endTime;
    /** ActivityKind 的编码。 */
    private int activityKind;
    /** 原始的摘要文件字节。 */
    private byte[] rawSummaryData;
    /** 各项数据，JSON 文本，见 ActivitySummaryData。 */
    private String summaryData;
    private String rawDetailsPath;

    public Long getId() {
        return id;
    }

    public void setId(final Long id) {
        this.id = id;
    }

    public Date getStartTime() {
        return startTime;
    }

    public void setStartTime(final Date startTime) {
        this.startTime = startTime;
    }

    public Date getEndTime() {
        return endTime;
    }

    public void setEndTime(final Date endTime) {
        this.endTime = endTime;
    }

    public int getActivityKind() {
        return activityKind;
    }

    public void setActivityKind(final int activityKind) {
        this.activityKind = activityKind;
    }

    public byte[] getRawSummaryData() {
        return rawSummaryData;
    }

    public void setRawSummaryData(final byte[] rawSummaryData) {
        this.rawSummaryData = rawSummaryData;
    }

    public String getSummaryData() {
        return summaryData;
    }

    public void setSummaryData(final String summaryData) {
        this.summaryData = summaryData;
    }

    public String getRawDetailsPath() {
        return rawDetailsPath;
    }

    public void setRawDetailsPath(final String rawDetailsPath) {
        this.rawDetailsPath = rawDetailsPath;
    }
}
