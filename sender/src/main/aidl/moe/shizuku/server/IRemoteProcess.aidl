// 照搬自 Shizuku-API（Copyright (c) 2021 RikkaW，MIT 许可证，全文见 sender/third_party/Shizuku-API-LICENSE.txt）。
// 事务号（= n）是与 Shizuku 服务端约定的线协议，不要改。
package moe.shizuku.server;

interface IRemoteProcess {

    ParcelFileDescriptor getOutputStream();

    ParcelFileDescriptor getInputStream();

    ParcelFileDescriptor getErrorStream();

    int waitFor();

    int exitValue();

    void destroy();

    boolean alive();

    boolean waitForTimeout(long timeout, String unit);
}
