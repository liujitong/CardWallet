package xyz.mlxkj.cradwallet.data.repository

import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.LogoDao
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo

class LogoRepository(private val logoDao: LogoDao) {

    fun getAllLogos(): Flow<List<CardOrganizationLogo>> = logoDao.getAllLogos()

    suspend fun getLogoByOrganizationOnce(organization: String): CardOrganizationLogo? =
        logoDao.getLogoByOrganizationOnce(organization)

    suspend fun upsert(logo: CardOrganizationLogo) =
        logoDao.upsert(logo.copy(updatedAt = System.currentTimeMillis()))

    suspend fun delete(logo: CardOrganizationLogo) = logoDao.delete(logo)
}
