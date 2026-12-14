package xyz.mlxkj.cradwallet.data.repository

import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.BankDao
import xyz.mlxkj.cradwallet.data.entity.Bank

class BankRepository(private val bankDao: BankDao) {

    fun getAllBanks(): Flow<List<Bank>> = bankDao.getAllBanks()

    suspend fun getBankByCodeOnce(code: String): Bank? = bankDao.getBankByCodeOnce(code)

    suspend fun upsert(bank: Bank) =
        bankDao.upsert(bank.copy(updatedAt = System.currentTimeMillis()))

    suspend fun delete(bank: Bank) = bankDao.delete(bank)
}
