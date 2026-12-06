package yueyu.kernelsu.data.repository

import yueyu.kernelsu.data.model.Module
import yueyu.kernelsu.data.model.ModuleUpdateInfo

interface ModuleRepository {
    suspend fun getModules(): Result<List<Module>>
    suspend fun checkUpdate(module: Module): Result<ModuleUpdateInfo>
}
