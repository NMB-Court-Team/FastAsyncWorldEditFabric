/*
 * WorldEdit, a Minecraft world manipulation toolkit
 * Copyright (C) sk89q <http://www.sk89q.com>
 * Copyright (C) WorldEdit team and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.sk89q.worldedit.fabric.internal;

import com.sk89q.worldedit.coremc.CoreMcPermissionsProvider;
import net.minecraft.server.level.ServerPlayer;

import java.util.Set;

/**
 * Fabric 平台的权限检查入口。
 *
 * <p>Fabric Permission API 可用时，把权限查询交给该 API 上注册的处理器。没有处理器给出结果，
 * 或权限字符串无法映射成标识符时，{@link #hasPermission} 得到 null，回退到
 * {@link CreativeOpPermissionsProvider}，即只放行创造模式玩家与二级 OP。API 不可用时同样回退。</p>
 *
 * <p>Fabric Permission API 是独立模块，未安装时相关类型不在运行时类路径上。类初始化只用
 * {@link Class#forName} 探测，不初始化该类型。探测结果为真时，{@link #hasPermission}、
 * {@link #registerPermission} 和 {@link #registeredPermissions()} 才会引用
 * {@link FabricPermissionApiSupport}。探测结果为假时这些调用不加载该支持类。</p>
 */
public final class FabricPermissionsProvider implements CoreMcPermissionsProvider {

    private static final String FABRIC_PERMISSION_NODE_CLASS = "net.fabricmc.fabric.api.permission.v1.PermissionNode";
    private static final boolean FABRIC_PERMISSION_API_AVAILABLE = detectFabricPermissionApi();

    private final CoreMcPermissionsProvider fallback = new CreativeOpPermissionsProvider();

    @Override
    public boolean hasPermission(ServerPlayer player, String permission) {
        if (FABRIC_PERMISSION_API_AVAILABLE) {
            Boolean result = FabricPermissionApiSupport.checkPermission(player, permission);
            if (result != null) {
                return result;
            }
        }
        return fallback.hasPermission(player, permission);
    }

    @Override
    public void registerPermission(String permission) {
        fallback.registerPermission(permission);
        if (FABRIC_PERMISSION_API_AVAILABLE) {
            FabricPermissionApiSupport.registerPermission(permission);
        }
    }

    /**
     * 返回当时已经成功映射并缓存的权限字符串。
     *
     * <p>登记和查询都能写入这份缓存，不只是 {@link #registerPermission(String)}。
     * Fabric Permission API 不存在时返回空集合，不会因此加载该 API 的类型。
     * 集合是调用当时的副本。</p>
     *
     * @return 权限字符串，如 {@code worldedit.region.set}；API 不存在时为空集合
     */
    public static Set<String> registeredPermissions() {
        if (!FABRIC_PERMISSION_API_AVAILABLE) {
            return Set.of();
        }
        return FabricPermissionApiSupport.registeredPermissions();
    }

    /**
     * 探测 Fabric Permission API 模块是否可用。
     *
     * <p>只检查类型是否存在，不初始化该类；模块缺失时返回 {@code false}，后续调用不会再触碰
     * Fabric Permission API 的类型。</p>
     *
     * @return 模块存在时返回 {@code true}
     */
    private static boolean detectFabricPermissionApi() {
        try {
            Class.forName(FABRIC_PERMISSION_NODE_CLASS, false, FabricPermissionsProvider.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }
}
