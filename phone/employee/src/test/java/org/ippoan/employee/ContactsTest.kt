package org.ippoan.employee

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactsTest {
    @Test
    fun parsesContacts() {
        val json = """{"contacts":[
            {"name":"甲 太郎","login_id":"a@example.com","phones":["09000000001"]},
            {"name":"乙","login_id":null,"phones":[]}]}"""
        assertEquals(
            listOf(Contact("甲 太郎", "a@example.com", listOf("09000000001")), Contact("乙", null, emptyList())),
            Contacts.parse(json)
        )
    }

    @Test
    fun findsByNameOrNumber() {
        val contact = Contact("甲 太郎", null, listOf("09000000001"))
        for (query in listOf("", "甲太", "太郎", "甲 太郎", "090-0000", "0001")) assertTrue(query, contact.matches(query))
        assertFalse(contact.matches("乙"))
    }

    @Test
    fun talkUrlEscapesTheLoginId() = assertEquals(
        "https://line.worksmobile.com/message/send?version=18&emailList=a%2Bb%40example.com&callbackMainYn=N",
        Contacts.talkUrl("a+b@example.com")
    )
}
