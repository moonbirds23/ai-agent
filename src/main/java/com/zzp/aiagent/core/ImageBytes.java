package com.zzp.aiagent.core;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;

/** Small signature check used before untrusted image bytes cross into core. */
final class ImageBytes {
    private ImageBytes() {}
    static String mediaType(byte[] b) {
        if(b!=null && b.length>=8 && (b[0]&255)==0x89 && b[1]==0x50 && b[2]==0x4e && b[3]==0x47
                && b[4]==0x0d && b[5]==0x0a && b[6]==0x1a && b[7]==0x0a)return "image/png";
        if(b!=null && b.length>=3 && (b[0]&255)==0xff && (b[1]&255)==0xd8 && (b[2]&255)==0xff)return "image/jpeg";
        if(b!=null && b.length>=6 && b[0]=='G' && b[1]=='I' && b[2]=='F' && b[3]=='8'
                && (b[4]=='7'||b[4]=='9') && b[5]=='a')return "image/gif";
        if(b!=null && b.length>=12 && b[0]=='R' && b[1]=='I' && b[2]=='F' && b[3]=='F'
                && b[8]=='W' && b[9]=='E' && b[10]=='B' && b[11]=='P')return "image/webp";
        throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID,"图片内容与支持的真实格式不匹配");
    }
}
