package xyz.mlxkj.cradwallet.ui.wallet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardWithFaces
import xyz.mlxkj.cradwallet.data.entity.withFaces
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import javax.inject.Inject

/**
 * 历史卡片的 ViewModel（2.7）。
 *
 * 只做三件事：订阅非在用卡片、「恢复使用」、以及那个必须手动确认的「彻底删除」。
 * 恢复与删除都走 [CardRepository]，卡片注销后的资料保留策略由仓库层保证。
 *
 * 卡面已拆到 [CardFace]，这里把列表也换成 [CardWithFaces]（一次查齐卡面），
 * 界面才能拿到卡种名称与尾号。
 */
@HiltViewModel
class InactiveCardsViewModel @Inject constructor(
    private val repository: CardRepository
) : ViewModel() {

    val cards: StateFlow<List<CardWithFaces>> = repository.getInactiveCards()
        .flatMapLatest { cards ->
            if (cards.isEmpty()) flowOf(emptyList())
            else repository.observeFacesOfMany(cards.map { it.id })
                .map { faces -> cards.withFaces(faces) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 恢复为「正常使用」，卡片回到卡包并重新参与提醒。 */
    fun restore(card: Card) = viewModelScope.launch {
        repository.update(card.copy(lifecycleStatus = Card.LIFECYCLE_ACTIVE))
    }

    /**
     * 彻底删除。
     *
     * 这是高风险动作，卡片注销本身**不**走这里；只有用户在历史卡片页手动确认后才会调用。
     */
    fun deleteForever(card: Card) = viewModelScope.launch {
        repository.deleteById(card.id)
    }
}
