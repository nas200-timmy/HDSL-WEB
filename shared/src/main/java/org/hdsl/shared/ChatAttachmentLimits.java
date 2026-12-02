package org.hdsl.shared;

/**
 * 面板聊天与 Studio 共用的附件阈值（docs/chat.md §8、docs/studio.md §4）。
 *
 * <p>两份进程各自落盘，但用户看到的限制必须只有一套：同一张图在面板聊天
 * 能传、在 Studio 却被拒，或反过来，都是缺陷。阈值放在这里，两边编译时
 * 引入同一份源码（根项目的 shadowJar 与 studio 的 shadowJar 各打一次）。
 */
public final class ChatAttachmentLimits {

    /** 图片附件上限。 */
    public static final long MAX_IMAGE_BYTES = 20L * 1024 * 1024;

    /** 文档 / 音视频等非图片附件上限。 */
    public static final long MAX_DOCUMENT_BYTES = 50L * 1024 * 1024;

    /** 单条消息最多附件数。 */
    public static final int MAX_PER_MESSAGE = 8;

    /** 上传接口内联返回的文本预览长度。 */
    public static final int PREVIEW_CHARS = 2000;

    /** 文本附件分页读取的默认块大小。 */
    public static final int TEXT_PAGE_DEFAULT = 65_536;

    /** 文本附件分页读取允许的最大块大小。 */
    public static final int TEXT_PAGE_MAX = 200_000;

    private ChatAttachmentLimits() {
    }
}
