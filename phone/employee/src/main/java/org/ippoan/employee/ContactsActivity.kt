package org.ippoan.employee

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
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
        binding.refresh.setOnClickListener { load(byHand = true) }
        binding.list.adapter = rows
        binding.search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = render()
        })
        binding.callerName.setOnClickListener { askCallerName() }
        load()
    }

    override fun onResume() {
        super.onResume()
        binding.callerName.visibility = if (CallerNameService.canAsk(this)) View.VISIBLE else View.GONE
    }

    /** 着信のときに名前を出すアプリに選んでもらう。名前は通知で出すので、通知の許可も続けて求める */
    private fun askCallerName() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startActivityForResult(CallerNameService.askIntent(this), 0)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    /**
     * 控えがあればすぐ出し、サーバーには裏で確かめる。変わっていたら一覧を入れ替える。
     * @param byHand 「今すぐ更新」から。一覧は出したまま、結果を必ず知らせる
     */
    private fun load(byHand: Boolean = false) {
        binding.refresh.isEnabled = false
        binding.refresh.setText(R.string.contacts_refreshing)
        if (all.isEmpty()) message(R.string.contacts_loading, retry = false)
        thread {
            if (all.isEmpty()) Contacts.saved(this)?.let(::show)
            val result = runCatching { Contacts.sync(this) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                binding.refresh.isEnabled = true
                binding.refresh.setText(R.string.contacts_refresh)
                result.onSuccess {
                    if (it != null) show(it)
                    if (byHand) toast(if (it != null) R.string.contacts_updated else R.string.contacts_latest)
                }.onFailure {
                    // 中身は出さない (応答に名前と番号が入りうる)
                    Log.w("ContactsActivity", "連絡先を読めない (${it.javaClass.simpleName})")
                    if (it is Contacts.NotRegistered) {
                        all = emptyList()
                        shown = all
                        rows.notifyDataSetChanged()
                        message(R.string.contacts_not_registered, retry = false)
                    } else if (all.isEmpty()) message(R.string.contacts_failed, retry = true)
                    // 控えを出せているときは、自分で押したときだけ知らせる
                    else if (byHand) toast(R.string.contacts_failed)
                }
            }
        }
    }

    private fun show(contacts: List<Contact>) = runOnUiThread {
        all = contacts
        render()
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
            toast(failed)
        }
    }

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
