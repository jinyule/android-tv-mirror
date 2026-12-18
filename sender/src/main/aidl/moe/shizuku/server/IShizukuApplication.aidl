// 照搬自 Shizuku-API（Copyright (c) 2021 RikkaW，MIT 许可证，全文见 sender/third_party/Shizuku-API-LICENSE.txt）。
// 事务号（= n）是与 Shizuku 服务端约定的线协议，不要改。
package moe.shizuku.server;

interface IShizukuApplication {

    oneway void bindApplication(in Bundle data) = 1;

    oneway void dispatchRequestPermissionResult(int requestCode, in Bundle data) = 2;

    // Sui only
    void showPermissionConfirmation(int requestUid, int requestPid, in String requestPackageName, int requestCode) = 10000;
}