package uk.co.findit.satnav.core

/**
 * British names that aren't said as they are written. Made by hand; only names whose local
 * pronunciation is well known. The right-hand side is an ordinary-English respelling for
 * [SpokenSound], not a phonetic alphabet. The spelt form is always tried as well, because many
 * people (and the speech recogniser) say the name as written.
 *
 * Keys are single folded words, so "berwick" also covers Berwick-upon-Tweed and Berwick Road.
 */
object SaidDifferently {
    private val TABLE: Map<String, List<String>> = """
        steyning=stenning; happisburgh=hayzbruh; mousehole=mouzel; leicester=lester; gloucester=gloster
        worcester=wooster; bicester=bister; towcester=toaster; alcester=olster; wymondham=windum; costessey=cossy
        stiffkey=stookey; cley=cly; alnwick=annick; alnmouth=allanmouth; berwick=berrick; keswick=kezzick
        warwick=worrick; norwich=norridge,norritch; greenwich=grennitch; woolwich=woolitch; harwich=harritch
        dulwich=dullitch; ipswich=ipswitch; droitwich=droytwitch; southwark=suthuck; holborn=hoburn
        marylebone=marlibone; plaistow=plarstow; beaulieu=bewley; beaminster=bemminster; belvoir=beever
        launceston=larnson,lanson; fowey=foy; frome=froom; teignmouth=tinmuth; derby=darby; shrewsbury=shrowzbury
        slough=slau; loughborough=luffbruh; milngavie=mullguy; kirkcudbright=kircoobree; kirkcaldy=kircoddy
        culross=cooross; glamis=glarms; strathaven=strayven; hawick=hoyk; wemyss=weems; anstruther=ainster
        edinburgh=edinbruh; musselburgh=musselbruh; barnoldswick=barlick; slaithwaite=slawit,slathwaite
        altrincham=oltringam; cholmondeley=chumley; trottiscliffe=trozley; wrotham=rootam; meopham=meppam
        lympne=lim; bosham=bozzum; ardingly=ardinglie; lewes=lewis; selmeston=simson; alciston=ahlston; islay=eyela
        eyam=eem; rievaulx=reevo; masham=massam; woolfardisworthy=woolsery; leominster=lemster; ewell=yule
        bois=boyce; wisbech=wizbeach; ely=eely; hertford=hartford; salisbury=solzbury; puncknowle=punnel
        beaconsfield=beckonsfield; chiswick=chizzick; streatham=strettam; deptford=detford; dunwich=dunnitch
        fenwick=fennick; smethwick=smethick; reading=redding; cambridge=caymbridge; averham=airam
        penicuik=pennycook; kilconquhar=kinnucker; findochty=finnechty; wednesbury=wensbury; wednesfield=wensfield
        cogenhoe=cookno; groby=grooby; widemouth=widmuth; congresbury=coomsbury; keynsham=caynsham
        aldeburgh=awlbruh; hautbois=hobbis; postwick=pozzick; garboldisham=garblesham; heigham=hayam
        gillingham=jillingham; southwell=suthull; fulham=fullam; tottenham=totnam; clapham=clappam; balham=ballam
        lewisham=looisham; wapping=wopping; ruislip=ryeslip; isleworth=eyezelworth; romsey=rumsey; bamburgh=bambruh
        alnham=allnam; ulgham=uffam; cambois=cammus; bolsover=bolzover; poulton=polton; chideock=chidduck
        cerne=surn; bath=barth; mevagissey=mevagizzy; crewe=croo; caernarfon=cuhnarvon; conwy=conway
        llanelli=clanethly; llandudno=clandidno; llangollen=clangothlen; betws=betoos; dolgellau=dolgethly
        pwllheli=poothelly; machynlleth=mahuncleth; ystradgynlais=ustradgunlice; llandeilo=clandylo
        llandovery=clandovery; aberystwyth=aberistwith; bala=bahla; tywyn=towin; barmouth=barmuth; ynys=unnis
        oban=oaban; dalziel=deeyell; auchtermuchty=ocktermuckty; ecclefechan=ecklefeckan
        auchinleck=ockinleck,affleck; dumfries=dumfreece; ayr=air; lerwick=lerrick; rhyl=rill; quernmore=kwormer
    """.trimIndent().split(';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.associate { entry ->
        val (name, said) = entry.split('=')
        name to said.split(',')
    }

    /** Other ways to say these folded words, one word changed at a time (all of them where several are listed). */
    fun of(words: List<String>): List<List<String>> {
        // "-burgh" is usually "bruh", which [SpokenSound] assumes, but strangers and the recogniser say "burg".
        val asWritten = if (words.any { it.endsWith("burgh") }) listOf(words.map { if (it.endsWith("burgh")) it.dropLast(1) else it }) else emptyList()
        if (words.none { it in TABLE }) return asWritten
        val most = words.maxOf { TABLE[it]?.size ?: 0 }
        return asWritten + List(most) { n -> words.map { w -> TABLE[w]?.let { it[minOf(n, it.size - 1)] } ?: w } }
    }
}
