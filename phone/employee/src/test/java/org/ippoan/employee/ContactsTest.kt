package org.ippoan.employee

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsTest {
    @Test
    fun parsesContacts() {
        val json = """{"contacts":[
            {"name":"甲 太郎","kana":"コウ タロウ","login_id":"a@example.com","phones":["09000000001"]},
            {"name":"乙","login_id":null,"phones":[]}]}"""
        assertEquals(
            listOf(
                Contact("甲 太郎", "コウ タロウ", "a@example.com", listOf("09000000001")),
                Contact("乙", null, null, emptyList())
            ),
            Contacts.parse(json)
        )
    }

    @Test
    fun readsTheOwnerWhenTheServerSendsIt() {
        assertEquals("乙 花子", Contacts.parseOwner("""{"owner":{"name":"乙 花子"},"contacts":[]}"""))
        for (json in listOf("""{"contacts":[]}""", """{"owner":null}""", """{"owner":{"name":" "}}""", "x")) {
            assertEquals(json, null, Contacts.parseOwner(json))
        }
    }

    @Test
    fun theFirstOwnerNameStays() {
        val first = """{"owner":{"name":"乙 花子"},"contacts":[]}"""
        val renamed = """{"owner":{"name":"丙 花子"},"contacts":[{"name":"甲","phones":[]}]}"""
        val kept = Contacts.keepOwner(renamed, first)
        assertEquals("乙 花子", Contacts.parseOwner(kept))
        assertEquals(1, Contacts.parse(kept).size)
        // 名前の無い応答が来ても残る。同じ応答なら、控えと同じ物のまま (毎回「新しくなった」にしない)
        assertEquals("乙 花子", Contacts.parseOwner(Contacts.keepOwner("""{"contacts":[]}""", first)))
        assertEquals(kept, Contacts.keepOwner(renamed, kept))
        // 登録し直すと控えが消えているので、新しい名前になる
        assertEquals(renamed, Contacts.keepOwner(renamed, null))
        assertEquals(renamed, Contacts.keepOwner(renamed, """{"contacts":[]}"""))
    }

    @Test
    fun findsByNameOrNumber() {
        val contact = Contact("甲 太郎", "コウ タロウ", null, listOf("09000000001"))
        for (query in listOf("", "甲太", "太郎", "甲 太郎", "090-0000", "0001", "こうた", "コウ", "たろう")) {
            assertTrue(query, contact.matches(query))
        }
        for (query in listOf("乙", "おつ")) assertFalse(query, contact.matches(query))
        // フリガナの無い人は、名前と番号でだけ見つかる
        assertFalse(contact.copy(kana = null).matches("こう"))
    }

    @Test
    fun talkUrlEscapesTheLoginId() = assertEquals(
        "https://line.worksmobile.com/message/send?version=18&emailList=a%2Bb%40example.com&callbackMainYn=N",
        Contacts.talkUrl("a+b@example.com")
    )
}
