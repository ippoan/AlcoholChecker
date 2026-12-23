package org.ippoan.employee

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Toast
import org.ippoan.employee.databinding.ActivityContactsBinding
import org.ippoan.employee.databinding.RowContactBinding
import kotlin.concurrent.thread

/** 会社の連絡先: LINE WORKS のトークルームを開く・携帯の電話帳に 1 件ずつ保存する。 */
class ContactsActivity : Activity() {
    private lateinit var binding: ActivityContactsBinding
    private var all = emptyList<Contact>()
    private var shown = emptyList<Contact>()

    private val rows = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(RowContactBinding::bind)
                ?: RowContactBinding.inflate(layoutInflater, parent, false)
            val contact = shown[position]
            row.name.text = contact.name
            row.kana.text = contact.kana
            row.kana.visibility = if (contact.kana == null) View.GONE else View.VISIBLE
            row.phones.text = contact.phones.joinToString("  ").ifEmpty { getString(R.string.contact_no_phone) }
            row.talk.isEnabled = contact.loginId != null
            row.talk.setOnClickListener {
                contact.loginId?.let { open(Contacts.talkIntent(it), R.string.contact_no_lineworks) }
            }
            row.dial.isEnabled = contact.phones.isNotEmpty()
            row.dial.setOnClickListener { dial(contact) }
            row.save.isEnabled = contact.phones.isNotEmpty()
            row.save.setOnClickListener { open(Contacts.saveIntent(contact), R.string.contact_no_phonebook) }
            return row.root
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityContactsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.back.setOnClickListener { finish() }
        binding.retry.setOnClickListener { load() }
        binding.list.adapter = rows
        binding.search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = render()
        })
        load()
    }

    private fun load() {
        message(R.string.contacts_loading, retry = false)
        thread {
            val result = runCatching { Contacts.fetch(this) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess {
                    all = it
                    render()
                }.onFailure {
                    // 中身は出さない (応答に名前と番号が入りうる)
                    Log.w("ContactsActivity", "連絡先を読めない (${it.javaClass.simpleName})")
                    if (it is Contacts.NotRegistered) message(R.string.contacts_not_registered, retry = false)
                    else message(R.string.contacts_failed, retry = true)
                }
            }
        }
    }

    private fun render() {
        if (all.isEmpty()) return
        val query = binding.search.text.toString()
        shown = all.filter { it.matches(query) }
        rows.notifyDataSetChanged()
        if (shown.isEmpty()) message(R.string.contacts_none, retry = false)
        else binding.message.visibility = View.GONE
    }

    private fun message(text: Int, retry: Boolean) {
        binding.message.setText(text)
        binding.message.visibility = View.VISIBLE
        binding.retry.visibility = if (retry) View.VISIBLE else View.GONE
    }

    /** 番号が 2 つある人は、どちらにかけるかを選んでもらう */
    private fun dial(contact: Contact) {
        val call = { phone: String -> open(Contacts.dialIntent(phone), R.string.contact_no_dialer) }
        if (contact.phones.size == 1) return call(contact.phones[0])
        AlertDialog.Builder(this)
            .setTitle(contact.name)
            .setItems(contact.phones.toTypedArray()) { _, i -> call(contact.phones[i]) }
            .show()
    }

    private fun open(intent: Intent, failed: Int) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, failed, Toast.LENGTH_LONG).show()
        }
    }
}
