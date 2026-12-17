// MCU1 emulator: QtWebKit (closest to Tesla QtCarBrowser 601) driven by commands on stdin.
#include <QApplication>
#include <QWebView>
#include <QWebPage>
#include <QWebFrame>
#include <QWebSettings>
#include <QTouchEvent>
#include <QTouchDevice>
#include <QSocketNotifier>
#include <QTimer>
#include <QTextStream>
#include <QImage>
#include <QMouseEvent>
#include <QPainter>
#include <cstdio>
#include <iostream>
#include <map>

static QTextStream out(stdout);
class Page : public QWebPage {
public:
  QString ua;
  QString userAgentForUrl(const QUrl &) const override { return ua; }
  void javaScriptConsoleMessage(const QString &m, int line, const QString &src) override {
    out << "CONSOLE " << src << ":" << line << " " << m << "\n"; out.flush(); }
  void javaScriptAlert(QWebFrame *, const QString &m) override { out << "ALERT " << m << "\n"; out.flush(); }
};

int main(int argc, char **argv) {
  QApplication app(argc, argv);
  QWebView view; Page *page = new Page;
  page->ua = "Mozilla/5.0 (X11; GNU/Linux) AppleWebKit/601.1 (KHTML like Gecko) Tesla QtCarBrowser Safari/601.1";
  view.setPage(page);
  // Like a browser that keeps pages (Application Cache); TD_NO_APPCACHE=1 runs without it.
  if (!qEnvironmentVariableIsSet("TD_NO_APPCACHE")) {
    QWebSettings::globalSettings()->setAttribute(QWebSettings::OfflineWebApplicationCacheEnabled, true);
    QWebSettings::setOfflineWebApplicationCachePath(qEnvironmentVariable("TD_CACHE", "/tmp/emu1-appcache"));
  }
  view.setAttribute(Qt::WA_AcceptTouchEvents);
  view.resize(1160, 1288); view.show();
  QTouchDevice *dev = new QTouchDevice; dev->setType(QTouchDevice::TouchScreen);
  QTouchDevice::devices();
  QObject::connect(page->mainFrame(), &QWebFrame::javaScriptWindowObjectCleared, [](){});
  QObject::connect(&view, &QWebView::loadFinished, [](bool ok){ out << "LOADED " << ok << "\n"; out.flush(); });
  std::map<int, QTouchEvent::TouchPoint> pts;
  QSocketNotifier sn(fileno(stdin), QSocketNotifier::Read);
  QObject::connect(&sn, &QSocketNotifier::activated, [&](){
    std::string l; if (!std::getline(std::cin, l)) { app.quit(); return; }
    QString line = QString::fromStdString(l); QString cmd = line.section(' ', 0, 0); QString rest = line.section(' ', 1);
    if (cmd == "open") view.load(QUrl(rest));
    else if (cmd == "eval") { QVariant v = page->mainFrame()->evaluateJavaScript(rest); out << "EVAL " << v.toString() << "\n"; }
    else if (cmd == "shot") { QImage img(view.size(), QImage::Format_RGB32); QPainter p(&img); view.render(&p); p.end(); img.save(rest); out << "SHOT\n"; }
    else if (cmd == "touch") {
      // touch <begin|update|end> id:x:y[:state] ...   state p=pressed m=moved s=stationary r=released
      QStringList a = rest.split(' ', Qt::SkipEmptyParts); QString t = a.takeFirst();
      QList<QTouchEvent::TouchPoint> list; Qt::TouchPointStates all = 0;
      for (const QString &s : a) { QStringList f = s.split(':'); QTouchEvent::TouchPoint tp(f[0].toInt());
        QPointF pos(f[1].toDouble(), f[2].toDouble()); tp.setPos(pos); tp.setScreenPos(view.mapToGlobal(pos.toPoint())); tp.setScenePos(pos);
        Qt::TouchPointState st = Qt::TouchPointStationary; QString c = f.size() > 3 ? f[3] : "m";
        if (c == "p") st = Qt::TouchPointPressed; else if (c == "m") st = Qt::TouchPointMoved; else if (c == "r") st = Qt::TouchPointReleased;
        tp.setState(st); all |= st; list << tp; }
      QEvent::Type et = t == "begin" ? QEvent::TouchBegin : t == "end" ? QEvent::TouchEnd : QEvent::TouchUpdate;
      // Like Qt on the car: a TouchBegin the page does not take (no preventDefault) is turned into mouse events,
      // and that touch gets no more touch events.
      static bool mouseMode = false;
      if (et == QEvent::TouchBegin) mouseMode = false;
      QPointF p0 = list.isEmpty() ? QPointF() : list[0].pos();
      if (mouseMode) {
        QEvent::Type mt = et == QEvent::TouchEnd ? QEvent::MouseButtonRelease : QEvent::MouseMove;
        QMouseEvent me(mt, p0, view.mapToGlobal(p0.toPoint()), Qt::LeftButton, et == QEvent::TouchEnd ? Qt::NoButton : Qt::LeftButton, Qt::NoModifier);
        QApplication::sendEvent(&view, &me); out << "TOUCH mouse\n";
      } else {
        QTouchEvent ev(et, dev, Qt::NoModifier, all, list); ev.setTarget(&view); ev.setAccepted(false);
        bool r = QApplication::sendEvent(&view, &ev);
        if (et == QEvent::TouchBegin && !ev.isAccepted()) {
          mouseMode = true;
          QMouseEvent me(QEvent::MouseButtonPress, p0, view.mapToGlobal(p0.toPoint()), Qt::LeftButton, Qt::LeftButton, Qt::NoModifier);
          QApplication::sendEvent(&view, &me); out << "TOUCH begin-not-taken→mouse\n";
        } else out << "TOUCH " << r << "\n";
      } }
    else if (cmd == "quit") app.quit();
    out.flush();
  });
  return app.exec();
}
