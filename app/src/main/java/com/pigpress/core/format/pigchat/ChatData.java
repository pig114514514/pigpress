package com.pigpress.core.format.pigchat;

import java.util.ArrayList;
import java.util.List;

/** 一段聊天：双方称呼 + 消息列表（按时间升序）。 */
public class ChatData {
    public String myName = "我";
    public String otherName = "对方";
    /** 头像原始图片字节（PNG/JPEG），null=未设置。v3 起随文件存储。 */
    public byte[] myAvatar;
    public byte[] otherAvatar;
    /** 拍一拍后缀（微信机制：被拍者资料里设置的文案，拍一拍消息显示时自动带上）。v4 起随文件存储。 */
    public String myPat = "";
    public String otherPat = "";
    /** 媒体池：路径→原始字节。v5 起随 PIGC 存储；播放/编辑时文件缺失可从池回读。键=消息 content 里的路径。 */
    public java.util.LinkedHashMap<String, byte[]> mediaPool = new java.util.LinkedHashMap<>();
    public List<Msg> messages = new ArrayList<>();

    /** 拍一拍显示文案（微信规则：后缀跟被拍的人走）。targetOther: 被拍者是否为拍者的对侧。 */
    public String patText(boolean fromMe, boolean targetOther) {
        String mp = myPat == null ? "" : myPat;
        String op = otherPat == null ? "" : otherPat;
        if (fromMe) {
            if (!targetOther) return "我拍了拍自己" + mp;
            return "你拍了拍" + otherName + op;
        }
        if (!targetOther) return otherName + "拍了拍自己" + op;
        return otherName + "拍了拍你" + mp;
    }
}
