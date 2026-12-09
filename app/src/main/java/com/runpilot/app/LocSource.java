package com.runpilot.app;

/**
 * Xposed hook 的统一取数接口。
 *
 * 两个目标 App 的定位来源不同，因此拆成两个实现：
 *  - TrackState  : 步道乐跑 com.lptiyu.tanke —— 沿路线按时间推进的动态轨迹；
 *  - WechatState : 微信 com.tencent.mm      —— 固定在打卡点的静态位置（秒应小程序定位签到）。
 *
 * hook 层只认这个接口，不关心坐标是怎么算出来的。
 */
public interface LocSource {
    /** hook 是否应接管定位。 */
    boolean isActive();

    /** 此刻应上报的定位；不活跃时返回 null。 */
    TrackState.Fix current();
}
