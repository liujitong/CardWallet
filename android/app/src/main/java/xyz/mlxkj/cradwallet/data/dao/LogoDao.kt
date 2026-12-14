package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo

@Dao
interface LogoDao {

    /** 获取所有 Logo */
    @Query("SELECT * FROM card_organization_logos ORDER BY organization ASC")
    fun getAllLogos(): Flow<List<CardOrganizationLogo>>

    /** 按卡组织名称获取单个 Logo（一次性） */
    @Query("SELECT * FROM card_organization_logos WHERE organization = :organization")
    suspend fun getLogoByOrganizationOnce(organization: String): CardOrganizationLogo?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(logo: CardOrganizationLogo)

    @Delete
    suspend fun delete(logo: CardOrganizationLogo)
}
